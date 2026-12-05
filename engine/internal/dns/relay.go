// SPDX-License-Identifier: GPL-3.0-or-later

// Package dns implements the fake DNS of the engine (ADR-039): the relay
// that answers the queries sent by the apps (in practice netd) to the fake
// DNS address announced with addDnsServer, forwarding them unchanged to a
// resolver through a Forwarder (in clear text to the DNS servers of the
// network, or over DNS over TLS to the configured resolver, ADR-051), and
// the ECH public names collected from the answers (ADR-066). It never
// opens a socket by itself: the forwarders dial through upstream.Dialer
// (ADR-028), and TLS runs with tls.Client on those connections.
//
// The IP->name cache, the passive observation and the dns events arrive in
// M1-P5b.
package dns

import (
	"context"
	"fmt"
	"log/slog"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

// DefaultMaxInFlight bounds the queries being forwarded at the same time,
// over all the sessions; beyond it a query gets an immediate SERVFAIL. Each
// UDP exchange holds a 64 KiB buffer, so this also bounds that memory.
const DefaultMaxInFlight = 64

// maxTCPInFlight bounds the queries of one TCP session being forwarded at
// the same time (pipelining, RFC 7766 section 6.2.1.1); beyond it the
// session stops reading until one is answered.
const maxTCPInFlight = 8

// GenFunc returns the context of the current network generation: it is
// cancelled when the underlying network changes or the engine stops.
type GenFunc func() context.Context

// Config configures a Relay.
type Config struct {
	// Forwarder sends the queries to a resolver. Required.
	Forwarder Forwarder
	// ECHNames collects the ECH public names of the answers. Nil disables
	// the collection.
	ECHNames *ECHNames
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
	fwd     Forwarder
	ech     *ECHNames
	log     *slog.Logger
	onPanic func(string)
	sem     chan struct{}

	queries  atomic.Int64
	failures atomic.Int64
}

// NewRelay returns a relay; it starts no goroutine.
func NewRelay(cfg Config) (*Relay, error) {
	if cfg.Forwarder == nil {
		return nil, fmt.Errorf("dns: nil Forwarder")
	}
	if cfg.MaxInFlight <= 0 {
		cfg.MaxInFlight = DefaultMaxInFlight
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.New(slog.DiscardHandler)
	}
	return &Relay{
		fwd: cfg.Forwarder, ech: cfg.ECHNames, log: cfg.Logger, onPanic: cfg.OnPanic,
		sem: make(chan struct{}, cfg.MaxInFlight),
	}, nil
}

// Queries returns the number of queries received (Stats.dnsQueries).
func (r *Relay) Queries() int64 { return r.queries.Load() }

// Failures returns the number of queries answered with a SERVFAIL built by
// the engine (Stats.dnsFailures).
func (r *Relay) Failures() int64 { return r.failures.Load() }

// IsECHPublicName reports whether name is a known ECH public name.
func (r *Relay) IsECHPublicName(name string) bool { return r.ech.Contains(name) }

// ECHNamesLen returns the size of the set of ECH public names.
func (r *Relay) ECHNamesLen() int { return r.ech.Len() }

// ServeUDP answers the queries arriving on conn, the app side of one UDP
// 5-tuple towards the fake DNS (every datagram is a query), until conn
// fails or stays without queries for idle. Each query is forwarded on its
// own goroutine; ServeUDP waits for them, then closes conn. life is
// cancelled when the engine stops: queries in flight then get no answer.
func (r *Relay) ServeUDP(life context.Context, conn net.Conn, idle time.Duration, gen GenFunc) {
	var wg sync.WaitGroup
	defer func() { _ = conn.Close() }()
	defer wg.Wait()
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
		r.spawn(&wg, life, gen, append([]byte(nil), buf[:n]...), UDP, write, nil)
	}
}

// spawn handles query q on a new goroutine tracked by wg, or answers
// SERVFAIL at once if too many queries are in flight. done, if not nil,
// runs when the query is finished.
func (r *Relay) spawn(wg *sync.WaitGroup, life context.Context, gen GenFunc, q []byte, t Transport, write func([]byte) error, done func()) {
	select {
	case r.sem <- struct{}{}:
	default:
		r.queries.Add(1)
		r.failures.Add(1)
		_ = write(servFail(q))
		if done != nil {
			done()
		}
		return
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		defer func() { <-r.sem }()
		if done != nil {
			defer done()
		}
		defer r.recoverQuery()
		r.handle(life, gen, q, t, write)
	}()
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
// The response is examined (ECH public names) only after it is written,
// so the analysis never delays the app.
func (r *Relay) handle(life context.Context, gen GenFunc, q []byte, t Transport, write func([]byte) error) {
	r.queries.Add(1)
	resp, ok := r.exchange(life, gen, q, t)
	if !ok {
		return // the engine is stopping
	}
	if resp == nil {
		r.failures.Add(1)
		_ = write(servFail(q))
		return
	}
	if err := write(resp); err != nil {
		r.log.Debug("dns answer not delivered", "err", err)
	}
	r.observe(resp)
}

// exchange forwards q in the current network generation. A query cut off
// by a network change is forwarded once more, to the servers of the new
// network (UpdateConfig comes before OnNetworkChanged). It returns ok false
// if the engine is stopping (no answer at all) and a nil response if no
// resolver answered.
func (r *Relay) exchange(life context.Context, gen GenFunc, q []byte, t Transport) (resp []byte, ok bool) {
	for attempt := 0; ; attempt++ {
		g := gen()
		ans, err := r.fwd.Forward(g, q, t)
		if err == nil {
			return ans.Msg, true
		}
		if life.Err() != nil {
			return nil, false
		}
		if g.Err() != nil && attempt == 0 {
			continue
		}
		r.log.Debug("dns query failed", "err", err)
		return nil, true
	}
}

// observe collects the ECH public names of a resolver response. A panic of
// the parser only ends the analysis.
func (r *Relay) observe(resp []byte) {
	if r.ech == nil {
		return
	}
	defer func() {
		if p := recover(); p != nil {
			r.log.Error("recovered panic in dns relay", "component", "dns-observe")
			if r.onPanic != nil {
				r.onPanic("dns-observe")
			}
		}
	}()
	scanECHNames(resp, r.ech.Add)
}
