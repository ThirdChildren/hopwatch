// SPDX-License-Identifier: GPL-3.0-or-later

// Package dns implements the fake DNS of the engine (ADR-039): the relay
// that answers the queries sent by the apps (in practice netd) to the fake
// DNS address announced with addDnsServer, forwarding them unchanged to a
// resolver through a Forwarder (in clear text to the DNS servers of the
// network, or over DNS over TLS to the configured resolver, ADR-051), and
// the observation of the responses (observe.go): the IP->name cache, the
// ECH public names (ADR-066, ADR-072, ADR-075) and the dns events, for the
// answers of the relay and for those seen on the UDP/53 flows of the apps
// (M1-P5b). It never opens a socket by itself: the forwarders dial through
// upstream.Dialer (ADR-028), and TLS runs with tls.Client on those
// connections.
package dns

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// DefaultMaxInFlight bounds the queries being forwarded at the same time,
// over all the sessions; beyond it a query gets an immediate SERVFAIL. Each
// UDP exchange holds a 64 KiB buffer, so this also bounds that memory.
const DefaultMaxInFlight = 64

// maxTCPInFlight bounds the queries of one TCP session being forwarded at
// the same time (pipelining, RFC 7766 section 6.2.1.1); beyond it the
// session stops reading until one is answered.
const maxTCPInFlight = 8

// DefaultUIDTimeout bounds the wait for OwnerUID once the answer is
// written, as for the flows (ADR-064).
const DefaultUIDTimeout = 2 * time.Second

// GenFunc returns the context of the current network generation: it is
// cancelled when the underlying network changes or the engine stops.
type GenFunc func() context.Context

// Config configures a Relay.
type Config struct {
	// Forwarder sends the queries to a resolver. Required.
	Forwarder Forwarder
	// Observer examines the responses (IP->name cache, ECH public names,
	// dns events). Nil disables it.
	Observer *Observer
	// OwnerUID resolves the owner of the socket of a session (proto 6 or
	// 17, src = app side, dst = the fake DNS), -1 if unknown: the uid of
	// the dns events (ADR-039 point 6). Called once per session, in
	// parallel with its first query. Nil: -1.
	OwnerUID func(proto int, src, dst netip.AddrPort) int32
	// UIDTimeout bounds the wait for OwnerUID (DefaultUIDTimeout if <= 0).
	UIDTimeout time.Duration
	// MaxInFlight bounds the queries in flight (DefaultMaxInFlight if <= 0).
	MaxInFlight int
	// Logger is used for diagnostics (discarded if nil). No name or address
	// is ever logged above debug level.
	Logger *slog.Logger
	// OnPanic is called when a panic is recovered while handling a query.
	// Optional.
	OnPanic func(component string)
}

// Relay answers the queries sent to the fake DNS. Safe for concurrent use.
type Relay struct {
	fwd        Forwarder
	obs        *Observer
	ownerUID   func(proto int, src, dst netip.AddrPort) int32
	uidTimeout time.Duration
	log        *slog.Logger
	onPanic    func(string)
	sem        chan struct{}

	queries  atomic.Int64
	failures atomic.Int64
	overload atomic.Int64
}

// NewRelay returns a relay; it starts no goroutine.
func NewRelay(cfg Config) (*Relay, error) {
	if cfg.Forwarder == nil {
		return nil, fmt.Errorf("dns: nil Forwarder")
	}
	if cfg.MaxInFlight <= 0 {
		cfg.MaxInFlight = DefaultMaxInFlight
	}
	if cfg.UIDTimeout <= 0 {
		cfg.UIDTimeout = DefaultUIDTimeout
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.New(slog.DiscardHandler)
	}
	return &Relay{
		fwd: cfg.Forwarder, obs: cfg.Observer, ownerUID: cfg.OwnerUID, uidTimeout: cfg.UIDTimeout,
		log: cfg.Logger, onPanic: cfg.OnPanic, sem: make(chan struct{}, cfg.MaxInFlight),
	}, nil
}

// Queries returns the number of queries received (Stats.dnsQueries).
func (r *Relay) Queries() int64 { return r.queries.Load() }

// Failures returns the number of queries answered with a SERVFAIL built by
// the engine (Stats.dnsFailures), overload included.
func (r *Relay) Failures() int64 { return r.failures.Load() }

// Overload returns the number of queries answered with a SERVFAIL at once
// because MaxInFlight queries were in flight (Stats.dnsOverload, a part of
// Failures).
func (r *Relay) Overload() int64 { return r.overload.Load() }

// Peer is the 5-tuple of a session: Src is the app side, Dst the fake DNS
// address and port.
type Peer struct {
	Src, Dst netip.AddrPort
}

// dnsSession is one UDP 5-tuple or TCP connection towards the fake DNS. The
// owner of its socket is resolved once, at the first query, in parallel
// with the forwarding: the socket of netd may be gone once it has the
// answer.
type dnsSession struct {
	r     *Relay
	proto int
	peer  Peer

	once sync.Once
	done chan struct{}
	uid  int32 // written before done is closed
}

func (r *Relay) newSession(proto int, peer Peer) *dnsSession {
	return &dnsSession{r: r, proto: proto, peer: peer, done: make(chan struct{})}
}

// startUID starts resolving the owner on a goroutine tracked by wg, once.
// Without OwnerUID or without events the owner is -1 and nothing runs.
func (s *dnsSession) startUID(wg *sync.WaitGroup) {
	s.once.Do(func() {
		r := s.r
		if r.ownerUID == nil || r.obs == nil || r.obs.emit == nil {
			s.uid = flow.UnknownUID
			close(s.done)
			return
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			uid := int32(flow.UnknownUID)
			defer func() {
				s.uid = uid
				close(s.done)
			}()
			defer r.recoverQuery()
			uid = r.ownerUID(s.proto, s.peer.Src, s.peer.Dst)
		}()
	})
}

// waitUID returns the owner, or -1 if it is not known within the UID
// timeout or once life is done.
func (s *dnsSession) waitUID(life context.Context) int32 {
	select {
	case <-s.done:
		return s.uid
	default:
	}
	t := time.NewTimer(s.r.uidTimeout)
	defer t.Stop()
	select {
	case <-s.done:
		return s.uid
	case <-t.C:
	case <-life.Done():
	}
	return flow.UnknownUID
}

// peekUID returns the owner if it is already known, -1 otherwise.
func (s *dnsSession) peekUID() int32 {
	select {
	case <-s.done:
		return s.uid
	default:
		return flow.UnknownUID
	}
}

// ServeUDP answers the queries arriving on conn, the app side of the UDP
// 5-tuple peer towards the fake DNS (every datagram is a query), until
// conn fails or stays without queries for idle. Each query is forwarded on
// its own goroutine; ServeUDP waits for them, then closes conn. life is
// cancelled when the engine stops: queries in flight then get no answer.
func (r *Relay) ServeUDP(life context.Context, conn net.Conn, idle time.Duration, gen GenFunc, peer Peer) {
	var wg sync.WaitGroup
	defer func() { _ = conn.Close() }()
	defer wg.Wait()
	sess := r.newSession(flow.ProtoUDP, peer)
	bp := getBuf()
	defer putBuf(bp)
	buf := *bp
	write := func(resp []byte) error {
		_, err := conn.Write(resp)
		return err
	}
	for {
		if err := conn.SetReadDeadline(time.Now().Add(idle)); err != nil {
			return
		}
		n, err := conn.Read(buf)
		if err != nil {
			return
		}
		if !isQuery(buf[:n]) {
			continue // not a query: dropped, as a resolver would
		}
		r.spawn(&wg, life, gen, append([]byte(nil), buf[:n]...), UDP, write, nil, sess)
	}
}

// spawn handles query q on a new goroutine tracked by wg, or answers
// SERVFAIL at once if too many queries are in flight. done, if not nil,
// runs when the query no longer needs its slot (once the answer is
// written).
func (r *Relay) spawn(wg *sync.WaitGroup, life context.Context, gen GenFunc, q []byte, t Transport, write func([]byte) error, done func(), sess *dnsSession) {
	start := time.Now()
	_, _, parsed := queryQuestion(q)
	if !parsed {
		// Relayed all the same (the relay is transparent), but counted
		// (finding 31 of docs/plans/M1.md §13).
		r.obs.countMalformed()
	}
	sess.startUID(wg)
	select {
	case r.sem <- struct{}{}:
	default:
		r.queries.Add(1)
		r.failures.Add(1)
		r.overload.Add(1)
		_ = write(servFail(q))
		if done != nil {
			done()
		}
		r.obs.engineFailure(q, ErrClassOverload, answerInfo{
			via: ViaFake, uid: sess.peekUID(), ms: time.Since(start), hasMs: true,
		})
		return
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		released := false
		release := func() {
			if !released {
				released = true
				<-r.sem
				if done != nil {
					done()
				}
			}
		}
		defer release()
		defer r.recoverQuery()
		r.handle(life, gen, q, t, write, queryCtx{sess: sess, start: start, malformed: !parsed, release: release})
	}()
}

// queryCtx is the context of one query in the relay.
type queryCtx struct {
	sess      *dnsSession
	start     time.Time
	malformed bool // already counted in Stats.dnsMalformed
	// release frees the slots of the query; the event is produced after
	// it, so that the wait for the owner never holds a slot.
	release func()
}

// recoverQuery must be deferred by every query goroutine: a panic ends
// only that query (the app gets no answer and retries).
func (r *Relay) recoverQuery() {
	if p := recover(); p != nil {
		r.log.Error("recovered panic in dns relay")
		r.log.Debug("panic value", "component", "dns", "value", fmt.Sprint(p))
		if r.onPanic != nil {
			r.onPanic("dns")
		}
	}
}

// handle forwards one query and writes the answer: the resolver response
// unchanged, or a SERVFAIL built by the engine if no resolver answered.
// The response is examined (cache, ECH public names, dns event) only after
// it is written, so the analysis never delays the app. A truncated
// response on UDP (TC) is not examined: the app asks again over TCP and
// that complete response is (finding 49 of docs/plans/M1.md §13: no
// partial cache entries, no duplicate events).
func (r *Relay) handle(life context.Context, gen GenFunc, q []byte, t Transport, write func([]byte) error, qc queryCtx) {
	r.queries.Add(1)
	ans, err, ok := r.exchange(life, gen, q, t)
	if !ok {
		return // the engine is stopping
	}
	// The event is stamped when the answer is written (the flows of the
	// app follow it; DnsCorrelator allows them 1 s before the event), and
	// the cache learns the answer before the wait for the owner of the
	// socket, which only the event needs.
	info := answerInfo{via: ViaFake, hasMs: true}
	if ans.Msg == nil {
		r.failures.Add(1)
		_ = write(servFail(q))
		info.ms, info.at = time.Since(qc.start), r.obs.stamp()
		qc.release()
		info.uid = qc.sess.waitUID(life)
		class, path := failureClass(err)
		info.upstream = path
		r.obs.engineFailure(q, class, info)
		return
	}
	if err := write(ans.Msg); err != nil {
		r.log.Debug("dns answer not delivered", "err", err)
	}
	info.ms, info.at = time.Since(qc.start), r.obs.stamp()
	qc.release()
	if t == UDP && isTruncated(ans.Msg) {
		return
	}
	s, ok := r.obs.learn(ans.Msg, q, false, qc.malformed)
	if !ok {
		return
	}
	info.upstream = ans.Upstream
	info.uid = qc.sess.waitUID(life)
	r.obs.emitResponse(s, info)
}

// exchange forwards q in the current network generation. A query cut off
// by a network change is forwarded once more, to the servers of the new
// network (UpdateConfig comes before OnNetworkChanged). It returns ok false
// if the engine is stopping (no answer at all), and an Answer without a
// message, with the last error, if no resolver answered.
func (r *Relay) exchange(life context.Context, gen GenFunc, q []byte, t Transport) (ans Answer, err error, ok bool) {
	for attempt := 0; ; attempt++ {
		g := gen()
		ans, err := r.fwd.Forward(g, q, t)
		if err == nil {
			return ans, nil, true
		}
		if life.Err() != nil {
			return Answer{}, nil, false
		}
		if g.Err() != nil && attempt == 0 {
			continue
		}
		r.log.Debug("dns query failed", "err", err)
		return Answer{}, err, true
	}
}

// failureClass is the class of a failed exchange in the dns event of the
// SERVFAIL (Event.Err) and the path that class comes from (Event.Upstream,
// ADR-086): no_servers (no clear text server: network; no DoT resolver
// set: dot), the class of a DoT failure (dot, also when the fallback in
// clear text failed after it), or the class of the last error of the
// clear text servers (network). Never an address or a name.
func failureClass(err error) (class, path string) {
	if errors.Is(err, ErrNoServers) {
		return ErrClassNoServers, UpstreamNetwork
	}
	var de *DoTError
	switch {
	case errors.As(err, &de):
		return de.Class, UpstreamDoT
	case errors.Is(err, errDoTOff):
		return ErrClassNoServers, UpstreamDoT
	case errors.Is(err, errSuperseded):
		return ErrClassOther, UpstreamDoT
	}
	return dialClass(context.Background(), err), UpstreamNetwork
}
