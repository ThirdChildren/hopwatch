// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

var (
	appSide  = netip.MustParseAddrPort("10.111.222.1:40000")
	fakeSide = netip.MustParseAddrPort("10.111.222.2:53")
	edgeIP   = netip.MustParseAddr("203.0.113.5")
)

// uidRecorder is an OwnerUID that records its calls.
type uidRecorder struct {
	mu    sync.Mutex
	calls []string
	uid   int32
	gate  chan struct{} // if not nil, OwnerUID waits for it
}

func (u *uidRecorder) ownerUID(proto int, src, dst netip.AddrPort) int32 {
	if u.gate != nil {
		<-u.gate
	}
	u.mu.Lock()
	defer u.mu.Unlock()
	u.calls = append(u.calls, strconv.Itoa(proto)+" "+src.String()+" "+dst.String())
	return u.uid
}

func (u *uidRecorder) n() int {
	u.mu.Lock()
	defer u.mu.Unlock()
	return len(u.calls)
}

// eventsRelay is a relay with an observer, OwnerUID and the config of mod.
func eventsRelay(t *testing.T, f Forwarder, uid *uidRecorder, mod func(*Config)) (*Relay, *Observer, *evRecorder) {
	t.Helper()
	o, rec := newTestObserver(newFakeClock())
	cfg := Config{Forwarder: f, Observer: o, OwnerUID: uid.ownerUID}
	if mod != nil {
		mod(&cfg)
	}
	r, err := NewRelay(cfg)
	if err != nil {
		t.Fatal(err)
	}
	return r, o, rec
}

// peerSession runs ServeUDP for the 5-tuple appSide -> fakeSide until the
// test ends.
func peerSession(t *testing.T, r *Relay, relay net.Conn) {
	t.Helper()
	life, stop := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.ServeUDP(life, relay, 10*time.Second, func() context.Context { return life }, Peer{Src: appSide, Dst: fakeSide})
	}()
	t.Cleanup(func() {
		stop()
		_ = relay.Close()
		<-done
	})
}

func waitEvents(t *testing.T, rec *evRecorder, n int) []Event {
	t.Helper()
	waitFor(t, "dns events", func() bool { return len(rec.events()) >= n })
	evs := rec.events()
	if len(evs) != n {
		t.Fatalf("%d events, want %d: %+v", len(evs), n, evs)
	}
	return evs
}

// TestRelayEvents: one dns event per answer of the resolver, with the uid
// of the session socket (OwnerUID called once per session, with the
// 5-tuple of the app), the upstream, and the latency up to the answer
// written to the app, the failover time of the forwarder included.
func TestRelayEvents(t *testing.T) {
	const failover = 40 * time.Millisecond
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		time.Sleep(failover) // the first server did not answer
		return Answer{Msg: dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, edgeIP)}, nil), Upstream: UpstreamFallback}, nil
	})
	uid := &uidRecorder{uid: 1051}
	r, o, rec := eventsRelay(t, f, uid, nil)
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	for id := range uint16(2) {
		exchangeUDP(t, app, relay, dnsfake.Query(id, "www.example.org.", dnsmessage.TypeA))
	}
	evs := waitEvents(t, rec, 2)
	for _, e := range evs {
		if e.UID != 1051 || e.Via != ViaFake || e.Upstream != UpstreamFallback || e.Origin != OriginResolver ||
			e.QName != "www.example.org" || e.Err != "" || e.HasFlowID || !e.HasMs || e.Ms < failover.Milliseconds() {
			t.Errorf("event %+v", e)
		}
	}
	if uid.n() != 1 || uid.calls[0] != "17 "+appSide.String()+" "+fakeSide.String() {
		t.Errorf("OwnerUID calls %q", uid.calls)
	}
	if o.Lookup(edgeIP) != "www.example.org" {
		t.Error("answer not cached")
	}
}

// TestRelayEventUIDTimeout: an owner not known within UIDTimeout gives
// uid -1; the answer is never delayed by OwnerUID.
func TestRelayEventUIDTimeout(t *testing.T) {
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		return Answer{Msg: answer(q), Upstream: UpstreamNetwork}, nil
	})
	uid := &uidRecorder{uid: 1051, gate: make(chan struct{})}
	r, _, rec := eventsRelay(t, f, uid, func(c *Config) { c.UIDTimeout = 30 * time.Millisecond })
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	t.Cleanup(func() { close(uid.gate) }) // before the session ends (LIFO)
	start := time.Now()
	exchangeUDP(t, app, relay, dnsfake.Query(1, "a.example.", dnsmessage.TypeA))
	if el := time.Since(start); el > time.Second {
		t.Errorf("answer took %v", el)
	}
	if evs := waitEvents(t, rec, 1); evs[0].UID != -1 {
		t.Errorf("uid %d, want -1", evs[0].UID)
	}
}

// TestRelayEngineFailureEvents: a SERVFAIL of the engine is an event with
// origin engine, the class of the failure and the path it comes from
// (ADR-086: dot for a DoT failure, also after a failed fallback, and for
// no DoT resolver; network for the clear text servers); an NXDOMAIN of
// the resolver is an event with origin resolver.
func TestRelayEngineFailureEvents(t *testing.T) {
	dotErr := &DoTError{Class: ErrClassTLSVerify, Err: errors.New("x509")}
	errs := map[string]error{
		"a.example": ErrNoServers,
		"b.example": dotErr,
		"c.example": &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED},
		"d.example": fmt.Errorf("dns fallback after %w: %w", &DoTError{Class: ErrClassTimeout, Err: errors.New("t")}, &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}),
		"e.example": fmt.Errorf("dot forward: %w", errDoTOff),
		"f.example": errSuperseded,
	}
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		name, _, _ := queryQuestion(q)
		if err := errs[name]; err != nil {
			return Answer{}, err
		}
		return Answer{Msg: dnsfake.WithRCode(dnsfake.Reply(q, nil, nil), 3), Upstream: UpstreamDoT}, nil
	})
	r, o, rec := eventsRelay(t, f, &uidRecorder{uid: 7}, nil)
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	names := []string{"a.example.", "b.example.", "c.example.", "d.example.", "e.example.", "f.example.", "nx.example."}
	nx := len(names) - 1
	for i, name := range names {
		q := dnsfake.Query(uint16(i), name, dnsmessage.TypeA)
		got := exchangeUDP(t, app, relay, q)
		if i < nx && !bytes.Equal(got, servFail(q)) {
			t.Errorf("%s: no SERVFAIL", name)
		}
		waitEvents(t, rec, i+1)
	}
	evs := rec.events()
	for i, w := range []struct{ class, path string }{
		{ErrClassNoServers, UpstreamNetwork}, {ErrClassTLSVerify, UpstreamDoT}, {ErrClassRefused, UpstreamNetwork},
		{ErrClassTimeout, UpstreamDoT}, {ErrClassNoServers, UpstreamDoT}, {ErrClassOther, UpstreamDoT},
	} {
		if e := evs[i]; e.Origin != OriginEngine || e.Err != w.class || e.RCode != 2 || e.Upstream != w.path || e.UID != 7 || !e.HasMs {
			t.Errorf("event %d %+v, want err %s via %s", i, e, w.class, w.path)
		}
	}
	if e := evs[nx]; e.Origin != OriginResolver || e.RCode != 3 || e.Err != "" || e.Upstream != UpstreamDoT {
		t.Errorf("NXDOMAIN event %+v", e)
	}
	if r.Failures() != int64(nx) || r.Overload() != 0 || o.Malformed() != 0 {
		t.Errorf("failures %d, overload %d, malformed %d", r.Failures(), r.Overload(), o.Malformed())
	}
}

// TestRelayOverloadEvent: beyond MaxInFlight the SERVFAIL is counted in
// dnsOverload (a part of dnsFailures) and reported with err overload.
func TestRelayOverloadEvent(t *testing.T) {
	release := make(chan struct{})
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		select {
		case <-release:
		case <-ctx.Done():
		}
		return Answer{Msg: answer(q), Upstream: UpstreamNetwork}, nil
	})
	r, _, rec := eventsRelay(t, f, &uidRecorder{uid: 9}, func(c *Config) { c.MaxInFlight = 1 })
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	if _, err := app.WriteToUDP(dnsfake.Query(1, "a.example.", dnsmessage.TypeA), relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "first query in flight", func() bool { return r.Queries() == 1 })
	q2 := dnsfake.Query(2, "b.example.", dnsmessage.TypeAAAA)
	if got := exchangeUDP(t, app, relay, q2); !bytes.Equal(got, servFail(q2)) {
		t.Fatalf("over the limit: %x", got)
	}
	evs := waitEvents(t, rec, 1)
	if e := evs[0]; e.Origin != OriginEngine || e.Err != ErrClassOverload || e.QName != "b.example" || e.QType != "AAAA" || !e.HasMs {
		t.Errorf("overload event %+v", e)
	}
	close(release)
	waitEvents(t, rec, 2)
	if r.Overload() != 1 || r.Failures() != 1 || r.Queries() != 2 {
		t.Errorf("overload %d, failures %d, queries %d", r.Overload(), r.Failures(), r.Queries())
	}
}

// TestRelayMalformedQuery: a query (QR 0, at least 12 bytes) without a
// question that parses is relayed all the same and counted once in
// dnsMalformed, with no event.
func TestRelayMalformedQuery(t *testing.T) {
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		return Answer{Msg: servFail(q), Upstream: UpstreamNetwork}, nil // a header-only answer
	})
	r, o, rec := eventsRelay(t, f, &uidRecorder{}, nil)
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	junk := append(dnsfake.Query(5, "a.example.", dnsmessage.TypeA)[:12], 0xff, 0xff, 0xff)
	if got := exchangeUDP(t, app, relay, junk); msgID(got) != 5 {
		t.Fatalf("answer % x", got)
	}
	good := dnsfake.Query(6, "a.example.", dnsmessage.TypeA)
	exchangeUDP(t, app, relay, good)
	waitEvents(t, rec, 1)
	if o.Malformed() != 1 || r.Queries() != 2 {
		t.Errorf("malformed %d, queries %d", o.Malformed(), r.Queries())
	}
}

// TestRelayTruncatedUDP (finding 49): a truncated answer over UDP (TC, as
// fitUDP makes from a large DoT answer) reaches the app but produces no
// event and no cache entry; the complete answer over TCP that follows
// produces exactly one event and the entries.
func TestRelayTruncatedUDP(t *testing.T) {
	full := func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{
			dnsfake.CNAME("big.example.", 300, "edge.cdn.example."),
			dnsfake.A("edge.cdn.example.", 60, edgeIP),
		}, nil)
	}
	f := fwdFunc(func(ctx context.Context, q []byte, tr Transport) (Answer, error) {
		if tr == UDP {
			// Only the question survives the truncation, but a partial
			// answer would not be examined either.
			return Answer{Msg: dnsfake.WithTC(dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("big.example.", 60, edgeIP)}, nil)), Upstream: UpstreamDoT}, nil
		}
		return Answer{Msg: full(q), Upstream: UpstreamDoT}, nil
	})
	r, o, rec := eventsRelay(t, f, &uidRecorder{uid: 1051}, nil)
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	q := dnsfake.Query(0x4949, "big.example.", dnsmessage.TypeA)
	if got := exchangeUDP(t, app, relay, q); !isTruncated(got) {
		t.Fatal("no TC")
	}
	// The retry over TCP.
	tapp, trelay := net.Pipe()
	life, stop := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.ServeTCP(life, trelay, 10*time.Second, func() context.Context { return life }, Peer{Src: appSide, Dst: fakeSide})
	}()
	defer func() { stop(); _ = tapp.Close(); <-done }()
	go func() { _ = writeMsg(tapp, q) }()
	_ = tapp.SetReadDeadline(time.Now().Add(3 * time.Second))
	if got, err := readMsg(tapp); err != nil || !bytes.Equal(got, full(q)) {
		t.Fatalf("tcp answer %x, %v", got, err)
	}
	evs := waitEvents(t, rec, 1)
	if e := evs[0]; e.QName != "big.example" || len(e.Answers) != 2 || e.UID != 1051 {
		t.Errorf("event %+v", e)
	}
	time.Sleep(20 * time.Millisecond) // a late event of the UDP answer would show up
	if n := len(rec.events()); n != 1 || o.CacheLen() != 1 || o.Lookup(edgeIP) != "big.example" || o.Malformed() != 0 {
		t.Errorf("%d events, %d cache entries, malformed %d", n, o.CacheLen(), o.Malformed())
	}
}

// TestRelayNoEventsWithoutEmit: without events OwnerUID is never called.
func TestRelayNoEventsWithoutEmit(t *testing.T) {
	var calls atomic.Int32
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		return Answer{Msg: answer(q)}, nil
	})
	o := NewObserver(ObserverConfig{Cache: NewCache(0, nil)})
	r, err := NewRelay(Config{Forwarder: f, Observer: o, OwnerUID: func(int, netip.AddrPort, netip.AddrPort) int32 {
		calls.Add(1)
		return 1
	}})
	if err != nil {
		t.Fatal(err)
	}
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	exchangeUDP(t, app, relay, dnsfake.Query(1, "a.example.", dnsmessage.TypeA))
	waitFor(t, "cache entry", func() bool { return o.CacheLen() == 1 })
	if calls.Load() != 0 {
		t.Errorf("OwnerUID called %d times", calls.Load())
	}
}

// TestRelayLearnsBeforeTheOwner: the cache and the set of ECH public names
// learn an answer as soon as it is written, not once OwnerUID returns (the
// app connects right after the answer), and the event is stamped when the
// answer is written: DnsCorrelator accepts a flow at most 1 s before the
// event, and a slow OwnerUID (uid -1) is exactly when it must correlate.
func TestRelayLearnsBeforeTheOwner(t *testing.T) {
	clk := newFakeClock()
	o, rec := newTestObserver(clk)
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		return Answer{Msg: answer(q), Upstream: UpstreamNetwork}, nil
	})
	uid := &uidRecorder{uid: 10123, gate: make(chan struct{})}
	r, err := NewRelay(Config{Forwarder: f, Observer: o, OwnerUID: uid.ownerUID, UIDTimeout: time.Minute})
	if err != nil {
		t.Fatal(err)
	}
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	gate := sync.OnceFunc(func() { close(uid.gate) })
	t.Cleanup(gate) // before the session ends (LIFO)
	written := clk.now()
	exchangeUDP(t, app, relay, dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA))
	waitFor(t, "cache entry", func() bool { return o.Lookup(netip.MustParseAddr("203.0.113.7")) == "www.example.org" })
	if n := len(rec.events()); n != 0 {
		t.Fatalf("%d events before the owner is known", n)
	}
	clk.advance(5 * time.Second)
	gate()
	if evs := waitEvents(t, rec, 1); evs[0].UID != 10123 || evs[0].Ts != written.UnixMilli() {
		t.Errorf("event uid %d ts %d, want 10123 %d", evs[0].UID, evs[0].Ts, written.UnixMilli())
	}
}

// TestRelayAnswerNotRenamedByPassive (finding 57): the name that the relay
// of the fake DNS learnt for an address is not replaced by the answer of
// another app's own DNS server, observed on its UDP/53 flow, while the
// entry is valid; the passive answer still gives its event.
func TestRelayAnswerNotRenamedByPassive(t *testing.T) {
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		return Answer{Msg: answer(q), Upstream: UpstreamNetwork}, nil
	})
	r, o, rec := eventsRelay(t, f, &uidRecorder{uid: 10123}, nil)
	app, relay := udpPair(t)
	peerSession(t, r, relay)
	exchangeUDP(t, app, relay, dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA))
	waitEvents(t, rec, 1)

	shared := netip.MustParseAddr("203.0.113.7")
	q := dnsfake.Query(9, "decoy.example.", dnsmessage.TypeA)
	p := o.Passive(42, 10999)
	p.Query(q)
	p.Response(dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("decoy.example.", 7200, shared)}, nil))
	if evs := waitEvents(t, rec, 2); evs[1].Via != ViaPassive || evs[1].QName != "decoy.example" {
		t.Errorf("passive event %+v", evs[1])
	}
	if got := o.Lookup(shared); got != "www.example.org" {
		t.Errorf("Lookup = %q after a passive answer of another app, want www.example.org", got)
	}
}
