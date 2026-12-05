// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"net/netip"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dotfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// dotName is the TLS name of the test resolver.
const dotName = "dns.test"

// timerClock drives the timers of the DoT forwarder by hand.
type timerClock struct {
	mu     sync.Mutex
	now    time.Duration
	timers []*manualTimer
}

type manualTimer struct {
	c       *timerClock
	at      time.Duration
	f       func()
	stopped bool
	fired   bool
}

func (c *timerClock) AfterFunc(d time.Duration, f func()) stopper {
	c.mu.Lock()
	defer c.mu.Unlock()
	t := &manualTimer{c: c, at: c.now + d, f: f}
	c.timers = append(c.timers, t)
	return t
}

func (t *manualTimer) Stop() bool {
	t.c.mu.Lock()
	defer t.c.mu.Unlock()
	if t.stopped || t.fired {
		return false
	}
	t.stopped = true
	return true
}

// Now returns the fake time.
func (c *timerClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return time.Unix(0, 0).Add(c.now)
}

// Advance moves the time on and runs the timers that expire, in order.
func (c *timerClock) Advance(d time.Duration) {
	c.mu.Lock()
	c.now += d
	var due []*manualTimer
	keep := c.timers[:0]
	for _, t := range c.timers {
		switch {
		case t.stopped:
		case t.at <= c.now:
			t.fired = true
			due = append(due, t)
		default:
			keep = append(keep, t)
		}
	}
	c.timers = keep
	c.mu.Unlock()
	slices.SortFunc(due, func(a, b *manualTimer) int { return int(a.at - b.at) })
	for _, t := range due {
		t.f()
	}
}

// Armed returns the timers armed and not stopped.
func (c *timerClock) Armed() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	n := 0
	for _, t := range c.timers {
		if !t.stopped && !t.fired {
			n++
		}
	}
	return n
}

// dotEnv is a test CA, its trust store and a dialer redirecting the
// resolver addresses to loopback servers.
type dotEnv struct {
	t      *testing.T
	ca     *dotfake.CA
	roots  *RootStore
	clk    *timerClock
	dialer *countingDialer

	mu     sync.Mutex
	states []string
	dials  atomic.Int32
}

func newDotEnv(t *testing.T) *dotEnv {
	t.Helper()
	ca, err := dotfake.NewCA("HopWatch test CA")
	if err != nil {
		t.Fatal(err)
	}
	return &dotEnv{
		t: t, ca: ca, roots: NewRootStore(ca.Cert), clk: &timerClock{},
		dialer: &countingDialer{m: map[netip.Addr]netip.AddrPort{}},
	}
}

// server starts a DoT server with a valid certificate for dotName and
// maps addr to it.
func (e *dotEnv) server(addr netip.Addr, h dotfake.Handler) *dotfake.Server {
	e.t.Helper()
	cert, err := e.ca.ValidLeaf(dotName)
	if err != nil {
		e.t.Fatal(err)
	}
	return e.serverWith(addr, cert, h)
}

func (e *dotEnv) serverWith(addr netip.Addr, cert tls.Certificate, h dotfake.Handler) *dotfake.Server {
	e.t.Helper()
	s, err := dotfake.Start(cert, h)
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(s.Close)
	e.dialer.m[addr] = s.AddrPort()
	return s
}

// forwarder returns a forwarder for dotName at addrs, closed at the end of
// the test.
func (e *dotEnv) forwarder(addrs ...netip.Addr) *DoTForwarder {
	e.t.Helper()
	f := NewDoTForwarder(DoTOptions{
		Dialer:      e.dialer.dialer(),
		Server:      &DoTServer{Name: dotName, Addrs: addrs},
		Roots:       func() *RootStore { return e.roots },
		OnDialError: func(netip.AddrPort, error) { e.dials.Add(1) },
		OnState: func(state, class string) {
			e.mu.Lock()
			defer e.mu.Unlock()
			e.states = append(e.states, state+"/"+class)
		},
		clock: e.clk,
	})
	e.t.Cleanup(f.Close)
	return f
}

// blackhole maps addr to a listener that accepts TCP and never answers.
func (e *dotEnv) blackhole(addr netip.Addr) *dotfake.Blackhole {
	e.t.Helper()
	hole, err := dotfake.StartBlackhole()
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(hole.Close)
	e.dialer.m[addr] = hole.AddrPort()
	return hole
}

func (e *dotEnv) stateLog() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return slices.Clone(e.states)
}

func dotClass(err error) string {
	var de *DoTError
	if errors.As(err, &de) {
		return de.Class
	}
	return ""
}

func openConns(s *dotfake.Server) int {
	_, _, _, open := s.Stats()
	return open
}

// TestDoTQuery: the query reaches the resolver with an ID of the engine
// and otherwise unchanged; the response comes back unchanged with the ID
// of the app; the connection is reused.
func TestDoTQuery(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	f := e.forwarder(srvA)
	q := dnsfake.Query(0x4242, "www.example.org.", dnsmessage.TypeA)
	got, err := f.Forward(context.Background(), q)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, answer(q)) {
		t.Errorf("response %x, want %x", got, answer(q))
	}
	q2 := dnsfake.Query(0x4242, "www.example.org.", dnsmessage.TypeAAAA)
	if _, err := f.Forward(context.Background(), q2); err != nil {
		t.Fatal(err)
	}
	qs := s.Queries()
	if len(qs) != 2 {
		t.Fatalf("server got %d queries", len(qs))
	}
	if !bytes.Equal(qs[0][2:], q[2:]) {
		t.Errorf("server got %x, want %x apart from the ID", qs[0], q)
	}
	if msgID(qs[0]) == msgID(qs[1]) {
		t.Errorf("two queries in a row with the same ID %x on one connection", msgID(qs[0]))
	}
	if accepted, hs, _, _ := s.Stats(); accepted != 1 || hs != 1 {
		t.Errorf("connections/handshakes = %d/%d, want 1/1", accepted, hs)
	}
	if f.Queries() != 2 || f.Failures() != 0 || f.Handshakes() != 1 || f.State() != DoTOK {
		t.Errorf("queries/failures/handshakes/state = %d/%d/%d/%s", f.Queries(), f.Failures(), f.Handshakes(), f.State())
	}
	if got := e.stateLog(); !slices.Equal(got, []string{"ok/"}) {
		t.Errorf("states %v", got)
	}
}

// TestDoTOutOfOrder: two queries in flight on one connection, the second
// answered first.
func TestDoTOutOfOrder(t *testing.T) {
	e := newDotEnv(t)
	slow := make(chan struct{})
	s := e.server(srvA, func(q []byte) []byte {
		var p dnsmessage.Parser
		if _, err := p.Start(q); err == nil {
			if qq, err := p.Question(); err == nil && qq.Name.String() == "slow.example." {
				<-slow
			}
		}
		return answer(q)
	})
	f := e.forwarder(srvA)
	// Open the connection first, so that both queries share it.
	if _, err := f.Forward(context.Background(), dnsfake.Query(1, "a.example.", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	q1 := dnsfake.Query(0x1111, "slow.example.", dnsmessage.TypeA)
	q2 := dnsfake.Query(0x2222, "fast.example.", dnsmessage.TypeA)
	first := make(chan []byte, 1)
	done := make(chan []byte, 1)
	go func() {
		r, _ := f.Forward(context.Background(), q1)
		done <- r
	}()
	waitFor(t, "slow query at the server", func() bool { return len(s.Queries()) == 2 })
	go func() {
		r, _ := f.Forward(context.Background(), q2)
		first <- r
	}()
	select {
	case r := <-first:
		if !bytes.Equal(r, answer(q2)) {
			t.Errorf("fast answer %x", r)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the fast query waited for the slow one")
	}
	close(slow)
	if r := <-done; !bytes.Equal(r, answer(q1)) {
		t.Errorf("slow answer %x", r)
	}
	if accepted, _, _, _ := s.Stats(); accepted != 1 {
		t.Errorf("connections = %d, want 1", accepted)
	}
}

// TestDoTCertificates: a certificate for another name, expired or issued
// by an untrusted CA fails with tls_verify; no query is sent.
func TestDoTCertificates(t *testing.T) {
	other, err := dotfake.NewCA("untrusted")
	if err != nil {
		t.Fatal(err)
	}
	cases := map[string]func(e *dotEnv) (tls.Certificate, error){
		"wrong name": func(e *dotEnv) (tls.Certificate, error) { return e.ca.ValidLeaf("other.test") },
		"expired": func(e *dotEnv) (tls.Certificate, error) {
			return e.ca.Leaf(dotName, time.Now().Add(-48*time.Hour), time.Now().Add(-time.Hour))
		},
		"not yet valid": func(e *dotEnv) (tls.Certificate, error) {
			return e.ca.Leaf(dotName, time.Now().Add(time.Hour), time.Now().Add(48*time.Hour))
		},
		"untrusted CA": func(*dotEnv) (tls.Certificate, error) { return other.ValidLeaf(dotName) },
	}
	for name, mk := range cases {
		t.Run(name, func(t *testing.T) {
			e := newDotEnv(t)
			cert, err := mk(e)
			if err != nil {
				t.Fatal(err)
			}
			s := e.serverWith(srvA, cert, answer)
			f := e.forwarder(srvA)
			q := dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA)
			if _, err := f.Forward(context.Background(), q); dotClass(err) != ErrClassTLSVerify {
				t.Errorf("error %v, want tls_verify", err)
			}
			if n := len(s.Queries()); n != 0 {
				t.Errorf("%d queries sent over an unverified connection", n)
			}
			if f.Failures() != 1 || f.Handshakes() != 0 || f.State() != DoTFailing {
				t.Errorf("failures/handshakes/state = %d/%d/%s", f.Failures(), f.Handshakes(), f.State())
			}
			if got := e.stateLog(); !slices.Equal(got, []string{"failing/tls_verify"}) {
				t.Errorf("states %v", got)
			}
		})
	}
}

// TestDoTNoRoots: without trust anchors every query fails with tls_verify
// and no socket is opened.
func TestDoTNoRoots(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	e.roots = NewRootStore()
	f := e.forwarder(srvA)
	if _, err := f.Forward(context.Background(), dnsfake.Query(7, "a.example.", dnsmessage.TypeA)); dotClass(err) != ErrClassTLSVerify {
		t.Errorf("error %v, want tls_verify", err)
	}
	if accepted, _, _, _ := s.Stats(); accepted != 0 || e.dialer.dials.Load() != 0 {
		t.Errorf("connections %d, sockets %d: want none", accepted, e.dialer.dials.Load())
	}
	if f.State() != DoTFailing {
		t.Errorf("state %s", f.State())
	}
}

// TestDoTFailoverQueryTimeout: an address that does not answer within
// QueryTimeout is followed by the next one, which becomes the preferred
// address; the connection to the silent one is closed.
func TestDoTFailoverQueryTimeout(t *testing.T) {
	e := newDotEnv(t)
	silent := e.server(srvA, nil)
	good := e.server(srvB, answer)
	f := e.forwarder(srvA, srvB)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	go func() {
		got, err := f.Forward(context.Background(), q)
		if err == nil && !bytes.Equal(got, answer(q)) {
			err = errors.New("wrong answer")
		}
		res <- err
	}()
	waitFor(t, "query at the silent server", func() bool { return len(silent.Queries()) == 1 })
	select {
	case err := <-res:
		t.Fatalf("answered before the timeout: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	e.clk.Advance(DefaultDoTQueryTimeout)
	if err := <-res; err != nil {
		t.Fatal(err)
	}
	waitFor(t, "connection to the silent server closed", func() bool { return openConns(silent) == 0 })
	// The next query goes straight to the address that answered.
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if n := len(silent.Queries()); n != 1 {
		t.Errorf("silent server got %d queries, want 1", n)
	}
	if n := len(good.Queries()); n != 2 {
		t.Errorf("good server got %d queries, want 2", n)
	}
	if f.Failures() != 0 || f.State() != DoTOK {
		t.Errorf("failures/state = %d/%s", f.Failures(), f.State())
	}
}

// TestDoTStagger: an address that accepts TCP but never completes the
// handshake does not hold the query: after Stagger the next address
// starts, answers and becomes the preferred one.
func TestDoTStagger(t *testing.T) {
	e := newDotEnv(t)
	hole := e.blackhole(srvA)
	good := e.server(srvB, answer)
	f := e.forwarder(srvA, srvB)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	go func() {
		got, err := f.Forward(context.Background(), q)
		if err == nil && !bytes.Equal(got, answer(q)) {
			err = errors.New("wrong answer")
		}
		res <- err
	}()
	waitFor(t, "connection to the black hole", func() bool { return hole.Accepted() == 1 })
	if accepted, _, _, _ := good.Stats(); accepted != 0 {
		t.Fatal("second address started before the stagger delay")
	}
	e.clk.Advance(DefaultDoTStagger)
	if err := <-res; err != nil {
		t.Fatal(err)
	}
	// The next query goes straight to the address that answered.
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if n := len(good.Queries()); n != 2 || hole.Accepted() != 1 {
		t.Errorf("good server got %d queries, black hole %d connections", n, hole.Accepted())
	}
	if f.Failures() != 0 || f.State() != DoTOK {
		t.Errorf("failures/state = %d/%s", f.Failures(), f.State())
	}
}

// TestDoTForwardTimeout (M-2): with every address silent (port 853
// filtered) a query fails after ForwardTimeout, before the 5 s of netd,
// with the class timeout. The failure is counted, and the hold-down
// window opened, when the last connection attempt fails too.
func TestDoTForwardTimeout(t *testing.T) {
	e := newDotEnv(t)
	hole := e.blackhole(srvA)
	e.dialer.m[srvB] = hole.AddrPort()
	f := e.forwarder(srvA, srvB)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	go func() {
		_, err := f.Forward(context.Background(), q)
		res <- err
	}()
	waitFor(t, "first address", func() bool { return hole.Accepted() == 1 })
	e.clk.Advance(DefaultDoTStagger)
	waitFor(t, "second address", func() bool { return hole.Accepted() == 2 })
	e.clk.Advance(DefaultDoTForwardTimeout - DefaultDoTStagger - time.Millisecond)
	select {
	case err := <-res:
		t.Fatalf("returned before the forward timeout: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	e.clk.Advance(time.Millisecond)
	if err := <-res; dotClass(err) != ErrClassTimeout {
		t.Errorf("error %v, want timeout", err)
	}
	if f.State() == DoTFailing || f.Failures() != 0 {
		t.Errorf("state/failures = %s/%d while connections are being opened", f.State(), f.Failures())
	}
	// The first address gives up at 5 s, the second one at 6 s.
	e.clk.Advance(DefaultDoTConnectTimeout - DefaultDoTForwardTimeout)
	e.clk.Advance(DefaultDoTStagger)
	waitFor(t, "failure", func() bool { return f.State() == DoTFailing })
	if f.Failures() != 1 || e.stateLog()[0] != "failing/timeout" {
		t.Errorf("failures/states = %d/%v", f.Failures(), e.stateLog())
	}
	if _, err := f.Forward(context.Background(), q); !errors.Is(err, errHoldDown) {
		t.Errorf("after the failure: %v, want the hold-down", err)
	}
}

// TestDoTSlowHandshake: on a network where the connection takes longer
// than ForwardTimeout (but less than ConnectTimeout) the query that
// started it fails, but DoT is not failing: no hold-down window, so the
// next query waits for the connection instead of falling back.
func TestDoTSlowHandshake(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	slow := make(chan struct{})
	var once sync.Once
	release := func() { once.Do(func() { close(slow) }) }
	e.dialer.slow = map[netip.Addr]chan struct{}{srvA: slow}
	f := e.forwarder(srvA)
	t.Cleanup(release) // before f.Close
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	forward := func() {
		go func() {
			got, err := f.Forward(context.Background(), q)
			if err == nil && !bytes.Equal(got, answer(q)) {
				err = errors.New("wrong answer")
			}
			res <- err
		}()
	}
	forward()
	waitFor(t, "slow dial", func() bool { return e.dialer.slowed.Load() == 1 })
	e.clk.Advance(DefaultDoTForwardTimeout)
	if err := <-res; dotClass(err) != ErrClassTimeout {
		t.Fatalf("first query: %v, want timeout", err)
	}
	if f.State() == DoTFailing || f.Failures() != 0 {
		t.Errorf("state/failures = %s/%d after a slow handshake", f.State(), f.Failures())
	}
	forward() // not refused: it waits for the same connection
	waitFor(t, "second query", func() bool { return f.Queries() == 2 })
	release()
	if err := <-res; err != nil {
		t.Fatalf("second query: %v", err)
	}
	if accepted, _, _, _ := s.Stats(); accepted != 1 || f.State() != DoTOK || f.Failures() != 0 {
		t.Errorf("connections/state/failures = %d/%s/%d", accepted, f.State(), f.Failures())
	}
	if got := e.stateLog(); !slices.Equal(got, []string{"ok/"}) {
		t.Errorf("states %v", got)
	}
}

// TestDoTDialEndsHoldDown: a connection established after a failure (the
// dial outlived the query, another address failed) ends the hold-down
// window and the failing state at once.
func TestDoTDialEndsHoldDown(t *testing.T) {
	e := newDotEnv(t)
	good := e.server(srvB, answer) // srvA maps to a closed port: refused
	slow := make(chan struct{})
	var once sync.Once
	release := func() { once.Do(func() { close(slow) }) }
	e.dialer.slow = map[netip.Addr]chan struct{}{srvB: slow}
	f := e.forwarder(srvA, srvB)
	t.Cleanup(release)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	go func() {
		_, err := f.Forward(context.Background(), q)
		res <- err
	}()
	waitFor(t, "second address dialing", func() bool { return e.dialer.slowed.Load() == 1 })
	e.clk.Advance(DefaultDoTForwardTimeout)
	if err := <-res; dotClass(err) != ErrClassRefused {
		t.Fatalf("error %v, want refused", err)
	}
	if f.State() != DoTFailing {
		t.Fatalf("state %s", f.State())
	}
	if _, err := f.Forward(context.Background(), q); !errors.Is(err, errHoldDown) {
		t.Fatalf("in the window: %v", err)
	}
	release()
	waitFor(t, "connection established", func() bool { return f.State() == DoTOK })
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Errorf("after the connection: %v", err)
	}
	if len(good.Queries()) != 1 || f.Failures() != 1 {
		t.Errorf("queries/failures = %d/%d", len(good.Queries()), f.Failures())
	}
	if got := e.stateLog(); !slices.Equal(got, []string{"failing/refused", "ok/"}) {
		t.Errorf("states %v", got)
	}
}

// TestDoTHoldDown (M-2): after a failure the queries fail at once, with
// the class of the failure and without a socket, for HoldDown; then one
// query at a time tries DoT, and its connection ends the window. Reset ends
// the window too.
func TestDoTHoldDown(t *testing.T) {
	e := newDotEnv(t)
	e.server(srvA, answer)
	f := e.forwarder(srvA)
	// The dial of the probe waits for gate.
	gate := make(chan struct{})
	var once sync.Once
	open := func() { once.Do(func() { close(gate) }) }
	t.Cleanup(open) // before f.Close
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	e.dialer.deny.Store(true)
	if _, err := f.Forward(context.Background(), q); dotClass(err) != ErrClassProtect {
		t.Fatalf("error %v, want protect", err)
	}
	e.dialer.deny.Store(false)
	held := func(when string) {
		t.Helper()
		dials := e.dialer.dials.Load()
		if _, err := f.Forward(context.Background(), q); !errors.Is(err, errHoldDown) || dotClass(err) != ErrClassProtect {
			t.Errorf("%s: error %v, want the hold-down with the class protect", when, err)
		}
		if e.dialer.dials.Load() != dials {
			t.Errorf("%s: a socket was opened", when)
		}
	}
	held("in the window")
	e.clk.Advance(DefaultDoTHoldDown - time.Millisecond)
	held("at the end of the window")
	if f.Queries() != 1 || f.Failures() != 1 {
		t.Errorf("queries/failures = %d/%d: refused queries counted", f.Queries(), f.Failures())
	}
	e.clk.Advance(time.Millisecond)
	// One query tries DoT; the others still fail at once.
	e.dialer.gate = gate
	res := make(chan error, 1)
	go func() {
		_, err := f.Forward(context.Background(), q)
		res <- err
	}()
	waitFor(t, "probe dialing", func() bool { return e.dialer.dials.Load() == 2 })
	held("while a query tries DoT")
	open()
	if err := <-res; err != nil {
		t.Fatalf("probe: %v", err)
	}
	if _, err := f.Forward(context.Background(), q); err != nil || f.State() != DoTOK {
		t.Errorf("after the probe: %v, state %s", err, f.State())
	}
	// A network change ends the window at once.
	f.Reset()
	e.dialer.deny.Store(true)
	if _, err := f.Forward(context.Background(), q); dotClass(err) != ErrClassProtect {
		t.Fatalf("error %v, want protect", err)
	}
	e.dialer.deny.Store(false)
	f.Reset()
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Errorf("after Reset: %v", err)
	}
}

// TestDoTIdleClose: the connection closes after IdleTimeout without
// queries; then no timer is armed and no goroutine is left.
func TestDoTIdleClose(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	f := e.forwarder(srvA)
	rest := goleak.IgnoreCurrent()
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if n := e.clk.Armed(); n != 1 {
		t.Errorf("%d timers armed after a query, want 1 (idle)", n)
	}
	e.clk.Advance(DefaultDoTIdleTimeout - time.Millisecond)
	if openConns(s) != 1 {
		t.Fatal("closed before the idle timeout")
	}
	e.clk.Advance(time.Millisecond)
	waitFor(t, "idle close", func() bool { return openConns(s) == 0 })
	waitFor(t, "idle state", func() bool { return f.State() == DoTIdle })
	if n := e.clk.Armed(); n != 0 {
		t.Errorf("%d timers armed at rest", n)
	}
	goleak.VerifyNone(t, rest)
	if got := e.stateLog(); !slices.Equal(got, []string{"ok/", "idle/"}) {
		t.Errorf("states %v", got)
	}
	// A query after the close reconnects, with a full handshake.
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if _, hs, resumed, _ := s.Stats(); hs != 2 || resumed != 0 {
		t.Errorf("handshakes/resumed = %d/%d, want 2/0", hs, resumed)
	}
}

// TestDoTNoResumption (M-1): no TLS session is ever resumed, whether the
// connection was closed by the server, by the idle timeout or by Reset,
// although the server issues tickets.
func TestDoTNoResumption(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	f := e.forwarder(srvA)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	closeBy := []func(){
		s.CloseConns,
		func() { e.clk.Advance(DefaultDoTIdleTimeout) },
		f.Reset,
	}
	for i, closeConn := range closeBy {
		if _, err := f.Forward(context.Background(), q); err != nil {
			t.Fatalf("query %d: %v", i, err)
		}
		closeConn()
		waitFor(t, "connection closed", func() bool { return openConns(s) == 0 })
	}
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if _, hs, resumed, _ := s.Stats(); hs != 4 || resumed != 0 {
		t.Errorf("handshakes/resumed = %d/%d, want 4/0", hs, resumed)
	}
	if f.tlsConfig(dotName).ClientSessionCache != nil {
		t.Error("TLS configuration with a session cache")
	}
}

// TestDoTResetDuringDial (B-1): a dial cut off by Reset is not a failure:
// the query waiting for it dials again, on the new network.
func TestDoTResetDuringDial(t *testing.T) {
	e := newDotEnv(t)
	e.server(srvA, answer)
	gate := make(chan struct{})
	e.dialer.gate = gate
	f := e.forwarder(srvA)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	res := make(chan error, 1)
	go func() {
		got, err := f.Forward(context.Background(), q)
		if err == nil && !bytes.Equal(got, answer(q)) {
			err = errors.New("wrong answer")
		}
		res <- err
	}()
	waitFor(t, "dial in progress", func() bool { return e.dialer.dials.Load() == 1 })
	f.Reset()
	close(gate)
	if err := <-res; err != nil {
		t.Fatalf("query: %v", err)
	}
	if f.Failures() != 0 || f.Handshakes() != 1 || e.dials.Load() != 0 || e.dialer.dials.Load() != 2 {
		t.Errorf("failures/handshakes/dial errors/sockets = %d/%d/%d/%d, want 0/1/0/2",
			f.Failures(), f.Handshakes(), e.dials.Load(), e.dialer.dials.Load())
	}
}

// TestDoTReset: Reset closes the connection and forgets the TLS sessions
// (no resumption across networks); a query in flight is sent again.
func TestDoTReset(t *testing.T) {
	e := newDotEnv(t)
	var hold atomic.Bool
	release := make(chan struct{})
	s := e.server(srvA, func(q []byte) []byte {
		if hold.Load() {
			<-release
		}
		return answer(q)
	})
	f := e.forwarder(srvA)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	hold.Store(true)
	res := make(chan error, 1)
	go func() {
		got, err := f.Forward(context.Background(), q)
		if err == nil && !bytes.Equal(got, answer(q)) {
			err = errors.New("wrong answer")
		}
		res <- err
	}()
	waitFor(t, "query in flight", func() bool { return len(s.Queries()) == 2 })
	hold.Store(false)
	f.Reset()
	if err := <-res; err != nil {
		t.Fatalf("query in flight during Reset: %v", err)
	}
	close(release)
	if accepted, hs, resumed, _ := s.Stats(); accepted != 2 || hs != 2 || resumed != 0 {
		t.Errorf("connections/handshakes/resumed = %d/%d/%d, want 2/2/0", accepted, hs, resumed)
	}
	if f.Failures() != 0 {
		t.Errorf("failures = %d", f.Failures())
	}
}

// TestDoTServerClosesIdle: a resolver closing an idle connection (RFC 7858
// section 3.4) costs a new connection to the same address, never a
// failure nor a switch to the next address.
func TestDoTServerClosesIdle(t *testing.T) {
	e := newDotEnv(t)
	a := e.server(srvA, answer)
	b := e.server(srvB, answer)
	f := e.forwarder(srvA, srvB)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	for i := range 20 {
		if _, err := f.Forward(context.Background(), q); err != nil {
			t.Fatalf("query %d: %v", i, err)
		}
		a.CloseConns()
	}
	if accepted, _, _, _ := b.Stats(); accepted != 0 {
		t.Errorf("second address contacted %d times", accepted)
	}
	if f.Failures() != 0 || f.State() == DoTFailing {
		t.Errorf("failures/state = %d/%s", f.Failures(), f.State())
	}
	if accepted, _, _, _ := a.Stats(); accepted < 2 {
		t.Errorf("connections to the first address = %d", accepted)
	}
}

// TestDoTSetServer: another resolver closes the connections; the same one
// changes nothing; nil turns DoT off.
func TestDoTSetServer(t *testing.T) {
	e := newDotEnv(t)
	a := e.server(srvA, answer)
	b := e.server(srvB, answer)
	f := e.forwarder(srvA)
	q := dnsfake.Query(9, "www.example.org.", dnsmessage.TypeA)
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	f.SetServer(&DoTServer{Name: dotName, Addrs: []netip.Addr{srvA}})
	if openConns(a) != 1 {
		t.Error("the same resolver closed the connection")
	}
	f.SetServer(&DoTServer{Name: dotName, Addrs: []netip.Addr{srvB}})
	waitFor(t, "old connection closed", func() bool { return openConns(a) == 0 })
	if f.State() != DoTIdle {
		t.Errorf("state %s after a new resolver", f.State())
	}
	if _, err := f.Forward(context.Background(), q); err != nil {
		t.Fatal(err)
	}
	if len(b.Queries()) != 1 {
		t.Errorf("new resolver got %d queries", len(b.Queries()))
	}
	f.SetServer(nil)
	waitFor(t, "connection closed", func() bool { return openConns(b) == 0 })
	if _, err := f.Forward(context.Background(), q); !errors.Is(err, errDoTOff) {
		t.Errorf("off: %v", err)
	}
	if got := e.stateLog(); !slices.Equal(got, []string{"ok/", "idle/", "ok/", "off/"}) {
		t.Errorf("states %v", got)
	}
}

// TestDoTProtectRefused: a socket the platform does not protect is never
// connected; the error class is protect.
func TestDoTProtectRefused(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	e.dialer.deny.Store(true)
	f := e.forwarder(srvA)
	if _, err := f.Forward(context.Background(), dnsfake.Query(9, "a.example.", dnsmessage.TypeA)); dotClass(err) != ErrClassProtect || !errors.Is(err, upstream.ErrProtect) {
		t.Errorf("error %v, want protect", err)
	}
	if accepted, _, _, _ := s.Stats(); accepted != 0 {
		t.Errorf("%d connections without protection", accepted)
	}
	if e.dials.Load() != 1 || f.State() != DoTFailing {
		t.Errorf("dial errors/state = %d/%s", e.dials.Load(), f.State())
	}
}

// TestDoTPadding: a query with an OPT record is padded to a multiple of
// 128 bytes; a query without one is sent as it is (apart from the ID).
func TestDoTPadding(t *testing.T) {
	e := newDotEnv(t)
	s := e.server(srvA, answer)
	f := e.forwarder(srvA)
	plain := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)
	edns := queryOPT(2, "www.example.org.", 1232)
	for _, q := range [][]byte{plain, edns} {
		if _, err := f.Forward(context.Background(), q); err != nil {
			t.Fatal(err)
		}
	}
	qs := s.Queries()
	if !bytes.Equal(qs[0][2:], plain[2:]) {
		t.Errorf("query without OPT changed: %x", qs[0])
	}
	if len(qs[1])%PaddingBlock != 0 || len(qs[1]) == len(edns) {
		t.Errorf("query with OPT is %d bytes, want a multiple of %d", len(qs[1]), PaddingBlock)
	}
	if !hasPadding(t, qs[1]) {
		t.Error("no Padding option")
	}
}

// TestDoTRcodeRetry (finding 32): SERVFAIL, NOTIMP or REFUSED from one
// address is followed by one more address; a final answer wins; if both
// answer so, the last answer is returned and DoT is not failing.
func TestDoTRcodeRetry(t *testing.T) {
	e := newDotEnv(t)
	e.server(srvA, rcodeHandler(5))
	e.server(srvB, answer)
	third := e.server(srvC, answer)
	f := e.forwarder(srvA, srvB)
	q := dnsfake.Query(3, "www.example.org.", dnsmessage.TypeA)
	if got, err := f.Forward(context.Background(), q); err != nil || !bytes.Equal(got, answer(q)) {
		t.Errorf("got %x, %v; want the answer of the second address", got, err)
	}
	servfail := e.server(srvB, rcodeHandler(2))
	f2 := e.forwarder(srvA, srvB, srvC)
	got, err := f2.Forward(context.Background(), q)
	if err != nil || len(got) < 4 || got[3]&0x0f != 2 || msgID(got) != 3 {
		t.Errorf("got %x, %v; want the SERVFAIL of the second address", got, err)
	}
	if len(servfail.Queries()) != 1 || len(third.Queries()) != 0 {
		t.Errorf("second/third address got %d/%d queries, want 1/0", len(servfail.Queries()), len(third.Queries()))
	}
	if f2.Failures() != 0 || f2.State() != DoTOK {
		t.Errorf("failures/state = %d/%s", f2.Failures(), f2.State())
	}
	// NXDOMAIN is final.
	nx := newDotEnv(t)
	nxs := nx.server(srvA, rcodeHandler(3))
	nxb := nx.server(srvB, answer)
	f3 := nx.forwarder(srvA, srvB)
	if got, err := f3.Forward(context.Background(), q); err != nil || got[3]&0x0f != 3 {
		t.Errorf("NXDOMAIN: %x, %v", got, err)
	}
	if len(nxs.Queries()) != 1 || len(nxb.Queries()) != 0 {
		t.Error("NXDOMAIN was retried")
	}
}

// TestDoTCancel: a cancelled query returns at once, without a failure.
func TestDoTCancel(t *testing.T) {
	e := newDotEnv(t)
	silent := e.server(srvA, nil)
	f := e.forwarder(srvA)
	ctx, cancel := context.WithCancel(context.Background())
	res := make(chan error, 1)
	go func() {
		_, err := f.Forward(ctx, dnsfake.Query(9, "a.example.", dnsmessage.TypeA))
		res <- err
	}()
	waitFor(t, "query at the server", func() bool { return len(silent.Queries()) == 1 })
	cancel()
	if err := <-res; !errors.Is(err, context.Canceled) {
		t.Errorf("error %v", err)
	}
	if f.Failures() != 0 || f.State() == DoTFailing {
		t.Errorf("failures/state = %d/%s", f.Failures(), f.State())
	}
}

// TestDoTCloseWithQueries: Close ends the reader goroutines with queries
// in flight (goleak in TestMain).
func TestDoTCloseWithQueries(t *testing.T) {
	e := newDotEnv(t)
	e.server(srvA, nil)
	f := e.forwarder(srvA)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	res := make(chan error, 1)
	go func() {
		_, err := f.Forward(ctx, dnsfake.Query(9, "a.example.", dnsmessage.TypeA))
		res <- err
	}()
	waitFor(t, "connection", func() bool { return f.Handshakes() == 1 })
	f.Close()
	cancel()
	<-res
	if _, err := f.Forward(context.Background(), dnsfake.Query(9, "a.example.", dnsmessage.TypeA)); err == nil {
		t.Error("query after Close succeeded")
	}
}

// rcodeHandler answers every query with rcode.
func rcodeHandler(rcode byte) dotfake.Handler {
	return func(q []byte) []byte {
		r := dnsfake.Reply(q, nil, nil)
		r[3] = r[3]&0xf0 | rcode
		return r
	}
}

// queryOPT builds a query with an OPT record advertising size.
func queryOPT(id uint16, name string, size uint16) []byte {
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: id, RecursionDesired: true})
	_ = b.StartQuestions()
	_ = b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName(name), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	_ = b.StartAdditionals()
	var h dnsmessage.ResourceHeader
	if err := h.SetEDNS0(int(size), dnsmessage.RCodeSuccess, false); err != nil {
		panic(err)
	}
	if err := b.OPTResource(h, dnsmessage.OPTResource{}); err != nil {
		panic(err)
	}
	msg, err := b.Finish()
	if err != nil {
		panic(err)
	}
	return msg
}

// hasPadding reports whether msg parses and its OPT has a Padding option.
func hasPadding(t *testing.T, msg []byte) bool {
	t.Helper()
	var p dnsmessage.Parser
	if _, err := p.Start(msg); err != nil {
		t.Fatalf("padded query does not parse: %v", err)
	}
	_ = p.SkipAllQuestions()
	_ = p.SkipAllAnswers()
	_ = p.SkipAllAuthorities()
	for {
		h, err := p.AdditionalHeader()
		if err != nil {
			return false
		}
		if h.Type != dnsmessage.TypeOPT {
			_ = p.SkipAdditional()
			continue
		}
		r, err := p.OPTResource()
		if err != nil {
			t.Fatalf("OPT does not parse: %v", err)
		}
		for _, o := range r.Options {
			if o.Code == optPadding {
				return true
			}
		}
		return false
	}
}
