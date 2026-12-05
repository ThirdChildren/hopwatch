// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

// Addresses of the test DNS servers, redirected to dnsfake servers.
var (
	srvA = netip.MustParseAddr("192.0.2.53")
	srvB = netip.MustParseAddr("192.0.2.54")
	srvC = netip.MustParseAddr("2001:db8::53")
)

// answer is a Handler replying with one A record.
func answer(q []byte) []byte {
	return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, netip.MustParseAddr("203.0.113.7"))}, nil)
}

func startServer(t *testing.T, h dnsfake.Handler) *dnsfake.Server {
	t.Helper()
	s, err := dnsfake.Start(h)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

// countingDialer counts the dials and refuses protection when deny is set.
// With gate (set while no dial is in progress) every protection waits
// for gate to close. A dial to an address of slow (set before the first
// dial) waits for its channel to close before the socket exists, counted
// in slowed.
type countingDialer struct {
	dials  atomic.Int32
	deny   atomic.Bool
	m      map[netip.Addr]netip.AddrPort
	gate   chan struct{}
	slow   map[netip.Addr]chan struct{}
	slowed atomic.Int32
}

func (d *countingDialer) dialer() upstream.Dialer {
	return netpair.RedirectDialer{
		Inner: upstream.NewDirect(func(int) bool {
			d.dials.Add(1)
			if d.gate != nil {
				<-d.gate
			}
			return !d.deny.Load()
		}),
		Map: func(dst netip.AddrPort) netip.AddrPort {
			if ch := d.slow[dst.Addr()]; ch != nil {
				d.slowed.Add(1)
				<-ch
			}
			if to, ok := d.m[dst.Addr()]; ok {
				return to
			}
			return netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), 9) // discard: nothing answers
		},
	}
}

func TestForwarderUDPAndTCP(t *testing.T) {
	s := startServer(t, answer)
	d := &countingDialer{m: map[netip.Addr]netip.AddrPort{srvA: s.AddrPort()}}
	f := NewNetworkForwarder(d.dialer(), time.Second, nil)
	f.SetServers([]netip.Addr{srvA})
	q := dnsfake.Query(0x4242, "www.example.org.", dnsmessage.TypeA)
	for _, tr := range []Transport{UDP, TCP} {
		ans, err := f.Forward(context.Background(), q, tr)
		if err != nil {
			t.Fatalf("transport %d: %v", tr, err)
		}
		if !bytes.Equal(ans.Msg, answer(q)) || ans.Upstream != UpstreamNetwork {
			t.Errorf("transport %d: answer %x", tr, ans.Msg)
		}
	}
	qs := s.Queries()
	if len(qs) != 2 || !bytes.Equal(qs[0], q) || !bytes.Equal(qs[1], q) {
		t.Errorf("server got %x", qs)
	}
	if s.TCPConns() != 1 {
		t.Errorf("tcp connections = %d, want 1", s.TCPConns())
	}
	if d.dials.Load() != 2 {
		t.Errorf("protect calls = %d, want one per socket (2)", d.dials.Load())
	}
}

// TestForwarderFailover: a silent server costs one timeout, then the next
// server answers; the following query starts from the server that
// answered.
func TestForwarderFailover(t *testing.T) {
	const timeout = 150 * time.Millisecond
	silent := startServer(t, nil)
	good := startServer(t, answer)
	d := &countingDialer{m: map[netip.Addr]netip.AddrPort{srvA: silent.AddrPort(), srvB: good.AddrPort()}}
	f := NewNetworkForwarder(d.dialer(), timeout, nil)
	f.SetServers([]netip.Addr{srvA, srvB})
	q := dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA)
	start := time.Now()
	if _, err := f.Forward(context.Background(), q, UDP); err != nil {
		t.Fatal(err)
	}
	if el := time.Since(start); el < timeout || el > 10*timeout {
		t.Errorf("first answer after %v, want about %v", el, timeout)
	}
	start = time.Now()
	if _, err := f.Forward(context.Background(), q, UDP); err != nil {
		t.Fatal(err)
	}
	if el := time.Since(start); el >= timeout {
		t.Errorf("second answer after %v: the dead server was tried again", el)
	}
	if n := len(silent.Queries()); n != 1 {
		t.Errorf("silent server got %d queries, want 1", n)
	}
	// New servers: the preference is reset, the list order counts again.
	f.SetServers([]netip.Addr{srvB, srvA})
	if _, err := f.Forward(context.Background(), q, UDP); err != nil {
		t.Fatal(err)
	}
	if n := len(silent.Queries()); n != 1 {
		t.Errorf("silent server got %d queries after SetServers, want 1", n)
	}
}

func TestForwarderErrors(t *testing.T) {
	q := dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA)
	d := &countingDialer{}
	f := NewNetworkForwarder(d.dialer(), 100*time.Millisecond, nil)
	if _, err := f.Forward(context.Background(), q, UDP); !errors.Is(err, ErrNoServers) {
		t.Errorf("no servers: %v", err)
	}
	// Protection refused: no socket is connected, the error says why.
	s := startServer(t, answer)
	d.m = map[netip.Addr]netip.AddrPort{srvA: s.AddrPort()}
	d.deny.Store(true)
	f.SetServers([]netip.Addr{srvA})
	if _, err := f.Forward(context.Background(), q, UDP); !errors.Is(err, upstream.ErrProtect) {
		t.Errorf("protect refused: %v", err)
	}
	if n := len(s.Queries()); n != 0 {
		t.Errorf("server reached without protection: %d queries", n)
	}
	// A response with another ID is ignored (then the timeout).
	d.deny.Store(false)
	wrong := startServer(t, func(q []byte) []byte {
		r := answer(q)
		r[0] ^= 0xff
		return r
	})
	d.m[srvB] = wrong.AddrPort()
	f.SetServers([]netip.Addr{srvB})
	for _, tr := range []Transport{UDP, TCP} {
		if _, err := f.Forward(context.Background(), q, tr); err == nil {
			t.Errorf("transport %d: a response with another ID was accepted", tr)
		}
	}
	// Cancellation ends the exchange at once.
	silent := startServer(t, nil)
	d.m[srvC] = silent.AddrPort()
	f2 := NewNetworkForwarder(d.dialer(), time.Hour, nil)
	f2.SetServers([]netip.Addr{srvC})
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)
	start := time.Now()
	if _, err := f2.Forward(ctx, q, UDP); !errors.Is(err, context.Canceled) {
		t.Errorf("cancelled: %v", err)
	}
	if el := time.Since(start); el > time.Second {
		t.Errorf("cancellation took %v", el)
	}
}

// fwdFunc is a Forwarder made of a function.
type fwdFunc func(ctx context.Context, q []byte, t Transport) (Answer, error)

func (f fwdFunc) Forward(ctx context.Context, q []byte, t Transport) (Answer, error) {
	return f(ctx, q, t)
}

// udpPair returns the app side and the relay side of a UDP 5-tuple on
// loopback.
func udpPair(t *testing.T) (app *net.UDPConn, relay *net.UDPConn) {
	t.Helper()
	app, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	relay, err = net.DialUDP("udp4", nil, app.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = app.Close(); _ = relay.Close() })
	return app, relay
}

// exchangeUDP sends q from the app side and returns the answer.
func exchangeUDP(t *testing.T, app, relay *net.UDPConn, q []byte) []byte {
	t.Helper()
	if _, err := app.WriteToUDP(q, relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = app.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 65535)
	n, _, err := app.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("no answer: %v", err)
	}
	return buf[:n]
}

// session runs ServeUDP on relay until the test ends.
func session(t *testing.T, r *Relay, relay net.Conn, gen GenFunc) context.CancelFunc {
	t.Helper()
	life, stop := context.WithCancel(context.Background())
	if gen == nil {
		gen = func() context.Context { return life }
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.ServeUDP(life, relay, 10*time.Second, gen, Peer{})
	}()
	t.Cleanup(func() {
		stop()
		_ = relay.Close()
		<-done
	})
	return stop
}

func newRelay(t *testing.T, f Forwarder, obs *Observer) *Relay {
	t.Helper()
	r, err := NewRelay(Config{Forwarder: f, Observer: obs})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

// TestRelayUDP: the query reaches the server unchanged and the response
// comes back unchanged; the ECH public names of the response are learnt.
func TestRelayUDP(t *testing.T) {
	list := dnsfake.ECHConfigList(cfg("cover.example"))
	s := startServer(t, func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, list)}, nil)
	})
	d := &countingDialer{m: map[netip.Addr]netip.AddrPort{srvA: s.AddrPort()}}
	f := NewNetworkForwarder(d.dialer(), time.Second, nil)
	f.SetServers([]netip.Addr{srvA})
	ech := NewECHNames(0, nil)
	r := newRelay(t, f, NewObserver(ObserverConfig{ECHNames: ech}))
	app, relay := udpPair(t)
	session(t, r, relay, nil)
	q := dnsfake.Query(0x1111, "www.example.org.", dnsmessage.TypeHTTPS)
	got := exchangeUDP(t, app, relay, q)
	if qs := s.Queries(); len(qs) != 1 || !bytes.Equal(qs[0], q) {
		t.Errorf("server got %x, want %x", qs, q)
	}
	want := dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, list)}, nil)
	if !bytes.Equal(got, want) {
		t.Errorf("app got %x, want %x", got, want)
	}
	waitFor(t, "ech name", func() bool { return ech.Contains("cover.example") })
	if r.Queries() != 1 || r.Failures() != 0 || ech.Len() != 1 {
		t.Errorf("queries/failures/names = %d/%d/%d", r.Queries(), r.Failures(), ech.Len())
	}
}

func TestRelayServFail(t *testing.T) {
	f := NewNetworkForwarder((&countingDialer{}).dialer(), 100*time.Millisecond, nil)
	r := newRelay(t, f, nil)
	app, relay := udpPair(t)
	session(t, r, relay, nil)
	q := dnsfake.Query(0x2222, "www.example.org.", dnsmessage.TypeA)
	got := exchangeUDP(t, app, relay, q)
	if !bytes.Equal(got, servFail(q)) {
		t.Errorf("got %x, want SERVFAIL", got)
	}
	// Not queries: dropped without an answer.
	resp := answer(q)
	if _, err := app.WriteToUDP(resp, relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	if _, err := app.WriteToUDP(q[:5], relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	q2 := dnsfake.Query(0x2223, "www.example.org.", dnsmessage.TypeA)
	if got := exchangeUDP(t, app, relay, q2); msgID(got) != 0x2223 {
		t.Errorf("answer to %x after the junk", msgID(got))
	}
	if r.Queries() != 2 || r.Failures() != 2 {
		t.Errorf("queries/failures = %d/%d, want 2/2", r.Queries(), r.Failures())
	}
}

// TestRelayRetryOnNetworkChange: a query cut off by a network change is
// forwarded again in the new generation; one cut off by the stop gets no
// answer.
func TestRelayRetryOnNetworkChange(t *testing.T) {
	var mu sync.Mutex
	gen1, cut := context.WithCancel(context.Background())
	gen2, cancel2 := context.WithCancel(context.Background())
	defer cancel2()
	cur := gen1
	gen := func() context.Context {
		mu.Lock()
		defer mu.Unlock()
		return cur
	}
	var calls atomic.Int32
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		if calls.Add(1) == 1 {
			<-ctx.Done()
			return Answer{}, ctx.Err()
		}
		return Answer{Msg: answer(q), Upstream: UpstreamNetwork}, nil
	})
	r := newRelay(t, f, nil)
	app, relay := udpPair(t)
	session(t, r, relay, gen)
	time.AfterFunc(50*time.Millisecond, func() {
		mu.Lock()
		cur = gen2
		mu.Unlock()
		cut()
	})
	q := dnsfake.Query(0x3333, "www.example.org.", dnsmessage.TypeA)
	if got := exchangeUDP(t, app, relay, q); !bytes.Equal(got, answer(q)) {
		t.Errorf("got %x", got)
	}
	if calls.Load() != 2 || r.Failures() != 0 {
		t.Errorf("forward calls %d, failures %d", calls.Load(), r.Failures())
	}
}

// TestRelayStopInFlight: when the engine stops, a query in flight gets no
// answer and no goroutine is left (goleak in TestMain).
func TestRelayStopInFlight(t *testing.T) {
	entered := make(chan struct{})
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		close(entered)
		<-ctx.Done()
		return Answer{}, ctx.Err()
	})
	r := newRelay(t, f, nil)
	app, relay := udpPair(t)
	life, stop := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.ServeUDP(life, relay, 10*time.Second, func() context.Context { return life }, Peer{})
	}()
	q := dnsfake.Query(0x4444, "www.example.org.", dnsmessage.TypeA)
	if _, err := app.WriteToUDP(q, relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	<-entered
	stop()
	_ = relay.Close() // the stack closes the app side
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("ServeUDP did not return")
	}
	_ = app.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
	if n, _, err := app.ReadFromUDP(make([]byte, 512)); err == nil {
		t.Errorf("answer of %d bytes after the stop", n)
	}
	if r.Failures() != 0 {
		t.Errorf("failures = %d, want 0 (no SERVFAIL on stop)", r.Failures())
	}
}

// TestRelayInFlightLimit: beyond MaxInFlight a query gets SERVFAIL at once.
func TestRelayInFlightLimit(t *testing.T) {
	release := make(chan struct{})
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		select {
		case <-release:
		case <-ctx.Done():
		}
		return Answer{Msg: answer(q)}, nil
	})
	r, err := NewRelay(Config{Forwarder: f, MaxInFlight: 1})
	if err != nil {
		t.Fatal(err)
	}
	app, relay := udpPair(t)
	session(t, r, relay, nil)
	q1 := dnsfake.Query(1, "a.example.", dnsmessage.TypeA)
	if _, err := app.WriteToUDP(q1, relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "first query in flight", func() bool { return r.Queries() == 1 })
	q2 := dnsfake.Query(2, "b.example.", dnsmessage.TypeA)
	if got := exchangeUDP(t, app, relay, q2); !bytes.Equal(got, servFail(q2)) {
		t.Errorf("over the limit: %x", got)
	}
	close(release)
	_ = app.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 512)
	n, _, err := app.ReadFromUDP(buf)
	if err != nil || msgID(buf[:n]) != 1 {
		t.Fatalf("first answer: %v", err)
	}
}

// TestRelayPanic: a panic while forwarding ends only that query.
func TestRelayPanic(t *testing.T) {
	var panics atomic.Int32
	var calls atomic.Int32
	f := fwdFunc(func(ctx context.Context, q []byte, _ Transport) (Answer, error) {
		if calls.Add(1) == 1 {
			panic("boom")
		}
		return Answer{Msg: answer(q)}, nil
	})
	r, err := NewRelay(Config{Forwarder: f, OnPanic: func(string) { panics.Add(1) }})
	if err != nil {
		t.Fatal(err)
	}
	app, relay := udpPair(t)
	session(t, r, relay, nil)
	q1 := dnsfake.Query(1, "a.example.", dnsmessage.TypeA)
	if _, err := app.WriteToUDP(q1, relay.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "panic", func() bool { return panics.Load() == 1 })
	q2 := dnsfake.Query(2, "b.example.", dnsmessage.TypeA)
	if got := exchangeUDP(t, app, relay, q2); msgID(got) != 2 {
		t.Errorf("after the panic: %x", got)
	}
}

// TestRelayTCP: two queries on one connection, pipelined; the slow one is
// answered after the fast one (out of order). A message that is not a
// query ends the session.
func TestRelayTCP(t *testing.T) {
	slow := make(chan struct{})
	f := fwdFunc(func(ctx context.Context, q []byte, tr Transport) (Answer, error) {
		if tr != TCP {
			return Answer{}, errors.New("not tcp")
		}
		if msgID(q) == 1 {
			<-slow
		}
		return Answer{Msg: answer(q)}, nil
	})
	r := newRelay(t, f, nil)
	app, relay := net.Pipe()
	life, stop := context.WithCancel(context.Background())
	defer stop()
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.ServeTCP(life, relay, 10*time.Second, func() context.Context { return life }, Peer{})
	}()
	q1 := dnsfake.Query(1, "a.example.", dnsmessage.TypeA)
	q2 := dnsfake.Query(2, "b.example.", dnsmessage.TypeA)
	go func() {
		_ = writeMsg(app, q1)
		_ = writeMsg(app, q2)
	}()
	_ = app.SetReadDeadline(time.Now().Add(3 * time.Second))
	first, err := readMsg(app)
	if err != nil || !bytes.Equal(first, answer(q2)) {
		t.Fatalf("first answer %x, %v; want the answer to the second query", first, err)
	}
	close(slow)
	second, err := readMsg(app)
	if err != nil || !bytes.Equal(second, answer(q1)) {
		t.Fatalf("second answer %x, %v", second, err)
	}
	// A message that is not a query ends the session.
	go func() { _ = writeMsg(app, answer(q1)) }()
	if _, err := readMsg(app); !errors.Is(err, io.EOF) {
		t.Errorf("after a non-query: %v, want EOF", err)
	}
	<-done
	_ = app.Close()
	if r.Queries() != 2 {
		t.Errorf("queries = %d", r.Queries())
	}
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}
