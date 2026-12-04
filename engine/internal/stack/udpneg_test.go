// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// monoClock is a settable monotonic clock.
type monoClock struct{ t atomic.Int64 }

func (c *monoClock) now() time.Duration      { return time.Duration(c.t.Load()) }
func (c *monoClock) advance(d time.Duration) { c.t.Add(int64(d)) }

// toggleDialer fails every UDP dial with EPERM (no ACCESS_LOCAL_NETWORK)
// while fail is set, and counts the UDP dials.
type toggleDialer struct {
	inner upstream.Dialer
	fail  atomic.Bool
	// panicNext makes the next UDP dial panic.
	panicNext atomic.Bool
	udp       atomic.Int32
}

func (d *toggleDialer) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.inner.DialTCP(ctx, dst)
}

func (d *toggleDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	d.udp.Add(1)
	if d.panicNext.CompareAndSwap(true, false) {
		panic("dialer bug")
	}
	if d.fail.Load() {
		return nil, fmt.Errorf("dial udp: %w", syscall.EPERM)
	}
	return d.inner.DialUDP(ctx, dst)
}

type negEnv struct {
	*env
	rec    *flowRecorder
	oracle *uidOracle
	clk    *monoClock
	d      *toggleDialer
}

func newNegEnv(t *testing.T, maxNeg int) *negEnv {
	t.Helper()
	clk := &monoClock{}
	d := &toggleDialer{inner: loopbackDialer(allowAll)}
	d.fail.Store(true)
	e, rec, oracle := newFlowEnv(t, Config{Dialer: d, monoNow: clk.now, maxUDPNegative: maxNeg}, time.Hour)
	return &negEnv{env: e, rec: rec, oracle: oracle, clk: clk, d: d}
}

func (e *negEnv) assocs() int {
	e.st.mu.Lock()
	defer e.st.mu.Unlock()
	return len(e.st.udpAssocs)
}

func (e *negEnv) negLen() int {
	e.st.mu.Lock()
	defer e.st.mu.Unlock()
	return e.st.udpNeg.len()
}

// send writes one datagram on c and waits until the stack has dealt with
// it: dropped (UDPFailedDropped grows) or dialed (one more UDP dial, and
// the association gone again if the dial failed).
func (e *negEnv) send(t *testing.T, c net.Conn, wantDial bool) {
	t.Helper()
	dropped, dials := e.cnt.UDPFailedDropped.Load(), e.d.udp.Load()
	if _, err := c.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
	if wantDial {
		waitFor(t, "dial", 3*time.Second, func() bool { return e.d.udp.Load() == dials+1 })
		if e.d.fail.Load() {
			waitFor(t, "failed association gone", 3*time.Second, func() bool { return e.assocs() == 0 })
		}
		return
	}
	waitFor(t, "drop", 3*time.Second, func() bool { return e.cnt.UDPFailedDropped.Load() == dropped+1 })
	if e.d.udp.Load() != dials {
		t.Fatal("a dropped datagram was dialed")
	}
}

// TestUDPDialFailedOncePer5Tuple: 20 datagrams towards a destination whose
// dial fails make one failed flow and one OwnerUID call; 19 are dropped
// and counted. Retries follow the backoff (1 s, then 2 s) without events;
// the retry that succeeds opens a normal flow and removes the entry.
func TestUDPDialFailedOncePer5Tuple(t *testing.T) {
	srv := echoUDP(t)
	e := newNegEnv(t, 0)
	c, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	e.send(t, c, true)
	for range 19 {
		e.send(t, c, false)
	}
	if n := e.st.UDPNegEntries(); n != 1 {
		t.Errorf("UDPNegEntries = %d, want 1", n)
	}
	opens, closes := e.rec.ofKind(flow.KindOpen), e.rec.ofKind(flow.KindClose)
	if len(opens) != 1 || len(closes) != 1 || closes[0].Reason != flow.ReasonDialFailed || closes[0].Err != "permission" {
		t.Fatalf("events: %+v", e.rec.events())
	}
	if n := len(e.oracle.callList()); n != 1 {
		t.Errorf("OwnerUID calls = %d, want 1", n)
	}
	if n := e.cnt.UDPFailedDropped.Load(); n != 19 {
		t.Errorf("UDPFailedDropped = %d, want 19", n)
	}
	if n := e.cnt.DialErrorsBy[DialPermission].Load(); n != 1 {
		t.Errorf("permission dial errors = %d, want 1", n)
	}

	// After 1 s: one retry, which fails again silently.
	e.clk.advance(time.Second)
	e.send(t, c, true)
	e.clk.advance(1500 * time.Millisecond) // 2.5 s: within the 2 s backoff
	e.send(t, c, false)
	e.clk.advance(500 * time.Millisecond) // 3 s: retry time
	e.d.fail.Store(false)
	e.send(t, c, true)
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := c.Read(make([]byte, 16)); err != nil {
		t.Fatalf("no echo after the successful retry: %v", err)
	}
	opens = e.rec.ofKind(flow.KindOpen)
	if len(opens) != 2 || len(e.rec.ofKind(flow.KindClose)) != 1 || opens[1].UID != appUID {
		t.Fatalf("events after the retries: %+v", e.rec.events())
	}
	if n := len(e.oracle.callList()); n != 2 {
		t.Errorf("OwnerUID calls = %d, want 2 (first attempt and successful retry only)", n)
	}
	if e.negLen() != 0 || e.st.UDPNegEntries() != 0 {
		t.Error("the entry survived a successful dial")
	}
	if n := e.cnt.DialErrors.Load(); n != 2 {
		t.Errorf("dialErrors = %d, want 2 (first dial and failed retry)", n)
	}
}

// TestUDPNegativeClearedOnNetworkChange: ResetUpstream empties the table,
// so the next datagram dials again at once, as a new failed flow.
func TestUDPNegativeClearedOnNetworkChange(t *testing.T) {
	e := newNegEnv(t, 0)
	c, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, 9))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	e.send(t, c, true)
	e.send(t, c, false)
	e.st.ResetUpstream()
	if e.negLen() != 0 {
		t.Fatal("table not emptied")
	}
	e.send(t, c, true)
	waitFor(t, "second failed flow", 3*time.Second, func() bool { return len(e.rec.ofKind(flow.KindClose)) == 2 })
	if n := len(e.oracle.callList()); n != 2 {
		t.Errorf("OwnerUID calls = %d, want 2", n)
	}
}

// TestUDPNegativeLimitAndForget: the table keeps at most its limit (the
// least recently used 5-tuple goes first) and forgets an entry after 5
// minutes without datagrams.
func TestUDPNegativeLimitAndForget(t *testing.T) {
	e := newNegEnv(t, 3)
	var conns []net.Conn
	for i := range 5 {
		c, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, uint16(1000+i)))
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = c.Close() }()
		conns = append(conns, c)
		e.send(t, c, true)
		if n := e.negLen(); n > 3 {
			t.Fatalf("table of %d entries, limit 3", n)
		}
	}
	e.send(t, conns[4], false) // still there
	e.send(t, conns[0], true)  // evicted: dialed again, a new failed flow
	if n := len(e.rec.ofKind(flow.KindClose)); n != 6 {
		t.Errorf("failed flows = %d, want 6", n)
	}
	e.clk.advance(udpNegForget)
	e.send(t, conns[4], true) // forgotten
	if n := len(e.rec.ofKind(flow.KindClose)); n != 7 {
		t.Errorf("failed flows = %d, want 7", n)
	}
}

// TestUDPRetryPanic: a panic during a retry does not leave the entry
// marked as being retried (its datagrams would be dropped until a network
// change): the next datagram is a first attempt again.
func TestUDPRetryPanic(t *testing.T) {
	var panics atomic.Int32
	clk := &monoClock{}
	d := &toggleDialer{inner: loopbackDialer(allowAll)}
	d.fail.Store(true)
	ev, rec, _ := newFlowEnv(t, Config{Dialer: d, monoNow: clk.now, OnPanic: func(string) { panics.Add(1) }}, time.Hour)
	e := &negEnv{env: ev, rec: rec, clk: clk, d: d}
	c, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, 9))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	e.send(t, c, true)
	e.clk.advance(time.Second)
	d.panicNext.Store(true)
	e.send(t, c, true)
	if panics.Load() != 1 {
		t.Fatalf("panics = %d", panics.Load())
	}
	if e.negLen() != 0 {
		t.Error("entry left in the table after a panicking retry")
	}
	e.send(t, c, true) // dialed at once, not dropped
	waitFor(t, "second failed flow", 3*time.Second, func() bool { return len(e.rec.ofKind(flow.KindClose)) == 2 })
}

func TestUDPNegTableUnit(t *testing.T) {
	tb := newUDPNegTable(2)
	k := func(p uint16) udpKey {
		return udpKey{netip.AddrPortFrom(remoteV4, p), netip.AddrPortFrom(remoteV6, p)}
	}
	a, b, c := &udpNeg{key: k(1)}, &udpNeg{key: k(2)}, &udpNeg{key: k(3)}
	tb.put(a, 0)
	tb.put(b, 0)
	if tb.get(k(1), 0) != a { // a becomes the most recent
		t.Fatal("get a")
	}
	tb.put(c, 0)
	if tb.len() != 2 || tb.get(k(2), 0) != nil || tb.get(k(1), 0) != a || tb.get(k(3), 0) != c {
		t.Fatal("LRU eviction")
	}
	c.retrying = true
	if tb.get(k(3), udpNegForget) != c {
		t.Error("an entry being retried was forgotten")
	}
	if tb.get(k(1), udpNegForget) != nil || tb.len() != 1 {
		t.Error("forget")
	}
	tb.drop(&udpNeg{key: k(3)}) // another entry with the same key: no-op
	if tb.len() != 1 {
		t.Error("drop of a stale entry")
	}
	tb.clear()
	if tb.len() != 0 || tb.head != nil || tb.tail != nil {
		t.Error("clear")
	}
}
