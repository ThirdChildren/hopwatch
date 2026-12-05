// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// Transport is how a query reached the fake DNS.
type Transport uint8

// Transports of the queries.
const (
	UDP Transport = iota
	TCP
)

// Upstream labels of an Answer (the dns.upstream field of the events,
// docs/ENGINE_API.md).
const (
	// UpstreamNetwork: in clear text to the DNS servers of the network
	// (dnsUpstream "network").
	UpstreamNetwork = "network"
	// UpstreamDoT: over DNS over TLS to the configured resolver.
	UpstreamDoT = "dot"
	// UpstreamFallback: in clear text to the DNS servers of the network
	// after DoT failed (dnsFallback "network").
	UpstreamFallback = "fallback"
)

// Answer is the response of a resolver to a relayed query.
type Answer struct {
	// Msg is the response, unchanged (same ID as the query).
	Msg []byte
	// Upstream tells how the query left the phone (UpstreamNetwork, ...).
	Upstream string
}

// Forwarder sends a query (a complete DNS message, as received from the
// app) to a resolver and returns its response. Implementations must be safe
// for concurrent use and open their sockets only through upstream.Dialer
// (ADR-028). An error means that no resolver answered: the relay then
// answers SERVFAIL. ctx is cancelled when the network changes or the
// engine stops.
//
// NetworkForwarder relays in clear text, DoTForwarder (ADR-051) over DNS
// over TLS; Selector picks one of them from the configuration.
type Forwarder interface {
	Forward(ctx context.Context, query []byte, t Transport) (Answer, error)
}

// DefaultServerTimeout bounds the exchange with one server, connection
// included; then the next server is tried (ADR-039 point 3).
const DefaultServerTimeout = 2 * time.Second

// ErrNoServers is returned by NetworkForwarder.Forward when no DNS server
// is configured.
var ErrNoServers = errors.New("dns: no servers")

// errBadResponse is a reply that is not a response to the query.
var errBadResponse = errors.New("dns: malformed response")

// NetworkForwarder relays queries in clear text to the DNS servers of the
// underlying network (dnsUpstream "network", ADR-039): a protected socket
// per query, UDP for the queries that came over UDP and TCP for those that
// came over TCP, DefaultServerTimeout per server, then the next one. It
// starts from the last server that answered, so that a dead first server
// does not delay every query. A server that answers SERVFAIL, NOTIMP or
// REFUSED is followed by the next one, like the stub resolver of Android;
// if every server that answered did so, the last such answer is returned
// (finding 32 of docs/plans/M1.md §13).
type NetworkForwarder struct {
	dialer      upstream.Dialer
	timeout     time.Duration
	onDialError func(netip.AddrPort, error)
	servers     atomic.Pointer[serverList]
}

type serverList struct {
	addrs []netip.AddrPort
	// preferred is the index of the last server that answered.
	preferred atomic.Uint32
}

// NewNetworkForwarder returns a forwarder dialing through d, with timeout
// per server (DefaultServerTimeout if <= 0) and no server. onDialError, if
// not nil, is called for every failed dial (the engine counts them in
// dialErrors or protectErrors like the dials of the flows).
func NewNetworkForwarder(d upstream.Dialer, timeout time.Duration, onDialError func(netip.AddrPort, error)) *NetworkForwarder {
	if timeout <= 0 {
		timeout = DefaultServerTimeout
	}
	f := &NetworkForwarder{dialer: d, timeout: timeout, onDialError: onDialError}
	f.servers.Store(&serverList{})
	return f
}

// SetServers replaces the servers (port 53 implied). Queries in flight
// finish on the old list.
func (f *NetworkForwarder) SetServers(addrs []netip.Addr) {
	l := &serverList{addrs: make([]netip.AddrPort, 0, len(addrs))}
	for _, a := range addrs {
		l.addrs = append(l.addrs, netip.AddrPortFrom(a.Unmap(), 53))
	}
	f.servers.Store(l)
}

// Forward implements Forwarder.
func (f *NetworkForwarder) Forward(ctx context.Context, query []byte, t Transport) (Answer, error) {
	l := f.servers.Load()
	n := len(l.addrs)
	if n == 0 {
		return Answer{}, ErrNoServers
	}
	start := int(l.preferred.Load()) % n
	var err error
	var lastAnswer []byte
	for i := range n {
		idx := (start + i) % n
		sctx, cancel := context.WithTimeout(ctx, f.timeout)
		var resp []byte
		if t == TCP {
			resp, err = f.exchangeTCP(sctx, l.addrs[idx], query)
		} else {
			resp, err = f.exchangeUDP(sctx, l.addrs[idx], query)
		}
		cancel()
		if err == nil {
			if retryableRcode(resp) {
				lastAnswer = resp
				continue
			}
			if idx != start {
				l.preferred.Store(uint32(idx))
			}
			return Answer{Msg: resp, Upstream: UpstreamNetwork}, nil
		}
		if ctx.Err() != nil {
			return Answer{}, fmt.Errorf("dns forward: %w", context.Cause(ctx))
		}
	}
	if lastAnswer != nil {
		return Answer{Msg: lastAnswer, Upstream: UpstreamNetwork}, nil
	}
	return Answer{}, fmt.Errorf("dns forward: all %d servers failed: %w", n, err)
}

// HasServers reports whether at least one server is configured.
func (f *NetworkForwarder) HasServers() bool { return len(f.servers.Load().addrs) > 0 }

// exchangeUDP sends query to srv on a new protected UDP socket and waits
// for a response with the same ID until ctx is done. Datagrams that are
// not a response to the query are ignored.
func (f *NetworkForwarder) exchangeUDP(ctx context.Context, srv netip.AddrPort, query []byte) ([]byte, error) {
	c, err := f.dialer.DialUDP(ctx, srv)
	if err != nil {
		f.dialFailed(srv, err)
		return nil, err
	}
	defer closeOnDone(ctx, c)()
	if _, err := c.Write(query); err != nil {
		return nil, fmt.Errorf("dns udp write: %w", err)
	}
	bp := getBuf()
	defer putBuf(bp)
	buf := *bp
	id := msgID(query)
	for {
		n, err := c.Read(buf)
		if err != nil {
			return nil, fmt.Errorf("dns udp read: %w", ctxErr(ctx, err))
		}
		if isResponseTo(buf[:n], id) {
			return append([]byte(nil), buf[:n]...), nil
		}
	}
}

// exchangeTCP sends query to srv on a new protected TCP connection (RFC
// 7766 framing) and reads one response.
func (f *NetworkForwarder) exchangeTCP(ctx context.Context, srv netip.AddrPort, query []byte) ([]byte, error) {
	c, err := f.dialer.DialTCP(ctx, srv)
	if err != nil {
		f.dialFailed(srv, err)
		return nil, err
	}
	defer closeOnDone(ctx, c)()
	if err := writeMsg(c, query); err != nil {
		return nil, fmt.Errorf("dns tcp write: %w", ctxErr(ctx, err))
	}
	resp, err := readMsg(c)
	if err != nil {
		return nil, fmt.Errorf("dns tcp read: %w", ctxErr(ctx, err))
	}
	if !isResponseTo(resp, msgID(query)) {
		return nil, errBadResponse
	}
	return resp, nil
}

func (f *NetworkForwarder) dialFailed(srv netip.AddrPort, err error) {
	if f.onDialError != nil {
		f.onDialError(srv, err)
	}
}

// closeOnDone arms the deadline of c from ctx and closes c as soon as ctx
// is cancelled (a network change must not wait for the deadline). The
// returned function releases c.
func closeOnDone(ctx context.Context, c net.Conn) func() {
	if dl, ok := ctx.Deadline(); ok {
		_ = c.SetDeadline(dl)
	}
	stop := context.AfterFunc(ctx, func() { _ = c.Close() })
	return func() {
		stop()
		_ = c.Close()
	}
}

// ctxErr reports the cause of ctx if it is done (the socket error is then
// a consequence of it), err otherwise.
func ctxErr(ctx context.Context, err error) error {
	if ctx.Err() != nil {
		return context.Cause(ctx)
	}
	return err
}

// maxTCPMsg is the largest message of the TCP framing (2-byte length).
const maxTCPMsg = 1<<16 - 1

// writeMsg writes msg with its 2-byte length prefix in a single write.
func writeMsg(w io.Writer, msg []byte) error {
	if len(msg) > maxTCPMsg {
		return errors.New("dns: message too large for tcp")
	}
	b := make([]byte, 2+len(msg))
	binary.BigEndian.PutUint16(b, uint16(len(msg)))
	copy(b[2:], msg)
	_, err := w.Write(b)
	return err
}

// readMsg reads one length-prefixed message. A zero length is an error.
func readMsg(r io.Reader) ([]byte, error) {
	var l [2]byte
	if _, err := io.ReadFull(r, l[:]); err != nil {
		return nil, err
	}
	n := int(binary.BigEndian.Uint16(l[:]))
	if n == 0 {
		return nil, errBadResponse
	}
	msg := make([]byte, n)
	if _, err := io.ReadFull(r, msg); err != nil {
		if errors.Is(err, io.EOF) {
			err = io.ErrUnexpectedEOF
		}
		return nil, err
	}
	return msg, nil
}

// bufSize fits any UDP datagram.
const bufSize = 64 << 10

var bufPool = sync.Pool{New: func() any {
	b := make([]byte, bufSize)
	return &b
}}

func getBuf() *[]byte  { return bufPool.Get().(*[]byte) }
func putBuf(b *[]byte) { bufPool.Put(b) }
