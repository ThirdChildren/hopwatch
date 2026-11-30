// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"bytes"
	"context"
	"crypto/sha256"
	"io"
	"math/rand/v2"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// flowRecorder is a flow.Emitter keeping every event.
type flowRecorder struct {
	mu  sync.Mutex
	evs []flow.Event
}

func (r *flowRecorder) Emit(ev *flow.Event) {
	r.mu.Lock()
	r.evs = append(r.evs, *ev)
	r.mu.Unlock()
}

func (r *flowRecorder) events() []flow.Event {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]flow.Event(nil), r.evs...)
}

func (r *flowRecorder) ofKind(k flow.Kind) []flow.Event {
	var out []flow.Event
	for _, ev := range r.events() {
		if ev.Kind == k {
			out = append(out, ev)
		}
	}
	return out
}

// uidOracle is a fake OwnerUID that records its calls.
type uidOracle struct {
	mu    sync.Mutex
	calls []uidCall
	// fn, if set, computes the answer (may block); otherwise 10234.
	fn func(proto int, src, dst netip.AddrPort) int32
}

type uidCall struct {
	proto    int
	src, dst netip.AddrPort
}

const appUID = 10234

func (o *uidOracle) ownerUID(proto int, src, dst netip.AddrPort) int32 {
	o.mu.Lock()
	o.calls = append(o.calls, uidCall{proto, src, dst})
	fn := o.fn
	o.mu.Unlock()
	if fn != nil {
		return fn(proto, src, dst)
	}
	return appUID
}

func (o *uidOracle) callList() []uidCall {
	o.mu.Lock()
	defer o.mu.Unlock()
	return append([]uidCall(nil), o.calls...)
}

// newFlowEnv is newEnv with a flow tracker and a fake OwnerUID.
func newFlowEnv(t testing.TB, cfg Config, interval time.Duration) (*env, *flowRecorder, *uidOracle) {
	t.Helper()
	rec := &flowRecorder{}
	tr := flow.NewTracker(rec, flow.Options{UpdateInterval: interval})
	t.Cleanup(func() { tr.Close(flow.ReasonStop) }) // after the env cleanup
	oracle := &uidOracle{}
	cfg.Flows = tr
	cfg.OwnerUID = oracle.ownerUID
	return newEnv(t, cfg), rec, oracle
}

// lastOf returns the last event of kind k for flow id.
func lastOf(evs []flow.Event, id uint32, k flow.Kind) (flow.Event, bool) {
	var out flow.Event
	found := false
	for _, ev := range evs {
		if ev.ID == id && ev.Kind == k {
			out, found = ev, true
		}
	}
	return out, found
}

func localAddrPort(t *testing.T, c net.Conn) netip.AddrPort {
	t.Helper()
	ap, err := netip.ParseAddrPort(c.LocalAddr().String())
	if err != nil {
		t.Fatal(err)
	}
	return ap
}

// TestTCPFlowEvents: echo of 10 MB with SHA-256; flow_open with the UID and
// the app 5-tuple, flow_update with growing absolute counters, flow_close
// (fin) with the exact totals.
func TestTCPFlowEvents(t *testing.T) {
	const size = 10 << 20
	srv := echoTCP(t)
	e, rec, oracle := newFlowEnv(t, Config{}, 20*time.Millisecond)
	dst := netip.AddrPortFrom(remoteV4, srv.Port())
	c, err := e.dialTCP(dst)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	src := localAddrPort(t, c)

	sent := sha256.New()
	var werr error
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		rng := rand.New(rand.NewPCG(3, 4))
		chunk := make([]byte, 32<<10)
		for n := 0; n < size; n += len(chunk) {
			for i := range chunk {
				chunk[i] = byte(rng.Uint32())
			}
			sent.Write(chunk)
			if _, err := c.Write(chunk); err != nil {
				werr = err
				return
			}
		}
		werr = c.(interface{ CloseWrite() error }).CloseWrite()
	}()
	recv := sha256.New()
	n, err := io.Copy(recv, c)
	wg.Wait()
	_ = c.Close()
	if werr != nil || err != nil || n != size || !bytes.Equal(sent.Sum(nil), recv.Sum(nil)) {
		t.Fatalf("echo: wrote err %v, read %d err %v, checksum match %v", werr, n, err, bytes.Equal(sent.Sum(nil), recv.Sum(nil)))
	}
	waitFor(t, "flow_close", 3*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })

	opens := rec.ofKind(flow.KindOpen)
	if len(opens) != 1 {
		t.Fatalf("flow_open events = %+v", opens)
	}
	o := opens[0]
	if o.Proto != flow.ProtoTCP || o.UID != appUID || o.Src != src || o.Dst != dst {
		t.Errorf("flow_open = proto %d uid %d src %v dst %v; want 6 %d %v %v", o.Proto, o.UID, o.Src, o.Dst, appUID, src, dst)
	}
	if src.Addr() != netpair.AppV4 {
		t.Errorf("src %v is not the app address on the TUN", src)
	}
	ups := rec.ofKind(flow.KindUpdate)
	if len(ups) == 0 {
		t.Error("no flow_update during a 10 MB transfer")
	}
	for i := 1; i < len(ups); i++ {
		if ups[i].Up < ups[i-1].Up || ups[i].Down < ups[i-1].Down {
			t.Errorf("counters went down: %+v then %+v", ups[i-1], ups[i])
		}
	}
	cl := rec.ofKind(flow.KindClose)[0]
	if cl.ID != o.ID || cl.Reason != flow.ReasonFIN || cl.Up != size || cl.Down != size || cl.Err != "" {
		t.Errorf("flow_close = %+v, want fin %d/%d", cl, size, size)
	}
	if calls := oracle.callList(); len(calls) != 1 || calls[0] != (uidCall{6, src, dst}) {
		t.Errorf("OwnerUID calls = %+v, want one (6, %v, %v)", calls, src, dst)
	}
	if evs := rec.events(); evs[len(evs)-1].Kind != flow.KindClose {
		t.Error("an event follows flow_close")
	}
}

// TestOwnerUIDOncePerFlow: several TCP connections and UDP associations,
// one OwnerUID call each with the right protocol.
func TestOwnerUIDOncePerFlow(t *testing.T) {
	tsrv, usrv := echoTCP(t), echoUDP(t)
	e, rec, oracle := newFlowEnv(t, Config{}, time.Hour)
	for range 3 {
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := c.Write([]byte("x")); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadFull(c, make([]byte, 1)); err != nil {
			t.Fatal(err)
		}
		_ = c.Close()
	}
	for range 2 {
		u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV6, usrv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		for range 5 {
			udpRoundTrip(t, u, []byte("ping"))
		}
		_ = u.Close()
	}
	calls := oracle.callList()
	var tcp, udp int
	for _, c := range calls {
		switch c.proto {
		case 6:
			tcp++
		case 17:
			udp++
			if c.dst.Addr() != remoteV6 || c.src.Addr() != netpair.AppV6 {
				t.Errorf("udp call %+v", c)
			}
		}
	}
	if tcp != 3 || udp != 2 {
		t.Errorf("OwnerUID calls tcp=%d udp=%d, want 3 and 2: %+v", tcp, udp, calls)
	}
	if n := len(rec.ofKind(flow.KindOpen)); n != 5 {
		t.Errorf("%d flow_open, want 5", n)
	}
}

// hookDialer runs a hook before delegating each dial.
type hookDialer struct {
	upstream.Dialer
	beforeTCP, beforeUDP func(ctx context.Context) error
}

func (d hookDialer) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	if d.beforeTCP != nil {
		if err := d.beforeTCP(ctx); err != nil {
			return nil, err
		}
	}
	return d.Dialer.DialTCP(ctx, dst)
}

func (d hookDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	if d.beforeUDP != nil {
		if err := d.beforeUDP(ctx); err != nil {
			return nil, err
		}
	}
	return d.Dialer.DialUDP(ctx, dst)
}

// TestSlowOwnerUIDRunsWithTheDial: the dial does not start until OwnerUID
// has been called, and OwnerUID does not answer until the upstream server
// has accepted the connection. Only a lookup running beside the dial meets
// both; a lookup before the dial, or after it, stalls until a timeout and
// fails the test (deterministically, without relying on durations).
func TestSlowOwnerUIDRunsWithTheDial(t *testing.T) {
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	accepted := make(chan struct{})
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		close(accepted)
		_, _ = io.Copy(c, c)
		_ = c.Close()
	}()
	uidCalled := make(chan struct{})
	var uidOnce sync.Once
	var dialSawUID atomic.Bool
	gate := hookDialer{Dialer: loopbackDialer(allowAll), beforeTCP: func(ctx context.Context) error {
		select {
		case <-uidCalled:
			dialSawUID.Store(true)
		case <-time.After(3 * time.Second):
		case <-ctx.Done():
			return ctx.Err()
		}
		return nil
	}}
	e, rec, oracle := newFlowEnv(t, Config{Dialer: gate}, time.Hour)
	var waited atomic.Bool
	oracle.fn = func(int, netip.AddrPort, netip.AddrPort) int32 {
		uidOnce.Do(func() { close(uidCalled) })
		select {
		case <-accepted:
			waited.Store(true)
			time.Sleep(50 * time.Millisecond) // a slow binder call
			return 4242
		case <-time.After(3 * time.Second):
			return -7
		}
	}
	start := time.Now()
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, uint16(ln.Addr().(*net.TCPAddr).Port)))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer func() { _ = c.Close() }()
	elapsed := time.Since(start)
	if !waited.Load() {
		t.Fatal("OwnerUID did not see the upstream connection: the lookup delayed the dial")
	}
	if !dialSawUID.Load() {
		t.Fatal("the dial started before OwnerUID was called: the lookup did not run beside the dial")
	}
	// The app handshake waits for the UID (50 ms), not for UID + dial, nor
	// for the 2 s UID timeout (a wait for the UID before the dial).
	if elapsed < 50*time.Millisecond || elapsed > time.Second {
		t.Errorf("app connected after %v, want between OwnerUID (50 ms) and 1 s", elapsed)
	}
	if o := rec.ofKind(flow.KindOpen); len(o) != 1 || o[0].UID != 4242 {
		t.Errorf("flow_open = %+v, want uid 4242", o)
	}
}

// TestOwnerUIDTimeoutAndPanic: a lookup slower than UIDTimeout gives UID -1
// without holding the flow; a panicking one gives -1 and OnPanic.
func TestOwnerUIDTimeoutAndPanic(t *testing.T) {
	srv := echoTCP(t)
	var panics atomic.Int32
	e, rec, oracle := newFlowEnv(t, Config{UIDTimeout: 30 * time.Millisecond, OnPanic: func(string) { panics.Add(1) }}, time.Hour)
	release := make(chan struct{})
	defer close(release)
	oracle.fn = func(int, netip.AddrPort, netip.AddrPort) int32 {
		<-release
		return 1
	}
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	roundTripTCP(t, c, "slow uid")
	_ = c.Close()

	oracle.mu.Lock()
	oracle.fn = func(int, netip.AddrPort, netip.AddrPort) int32 { panic("binder died") }
	oracle.mu.Unlock()
	c, err = e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	roundTripTCP(t, c, "panicking uid")
	_ = c.Close()

	opens := rec.ofKind(flow.KindOpen)
	if len(opens) != 2 || opens[0].UID != flow.UnknownUID || opens[1].UID != flow.UnknownUID {
		t.Errorf("flow_open = %+v, want two with uid -1", opens)
	}
	if panics.Load() != 1 {
		t.Errorf("OnPanic calls = %d, want 1", panics.Load())
	}
	if got := e.st.cfg.Flows.UIDUnknown(); got != 2 {
		t.Errorf("UIDUnknown = %d, want 2", got)
	}
}

// TestUDPOwnerUIDBeforeDial: for UDP, OwnerUID is called before the
// upstream dial (ADR-041): a short exchange may be over once it returns.
func TestUDPOwnerUIDBeforeDial(t *testing.T) {
	srv := echoUDP(t)
	var oracle *uidOracle
	var callsAtDial atomic.Int32
	callsAtDial.Store(-1)
	d := hookDialer{Dialer: loopbackDialer(allowAll), beforeUDP: func(context.Context) error {
		callsAtDial.Store(int32(len(oracle.callList())))
		return nil
	}}
	e, _, o := newFlowEnv(t, Config{Dialer: d}, time.Hour)
	oracle = o
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	udpRoundTrip(t, u, []byte("q"))
	if got := callsAtDial.Load(); got != 1 {
		t.Errorf("OwnerUID calls when the UDP dial started = %d, want 1", got)
	}
}

// TestFlowOpenTsIsFirstPacket: flow_open.ts is the arrival of the first
// packet, not the end of the dial (ADR-063 point 3). The tracker clock is
// fake and the dialer moves it forward.
func TestFlowOpenTsIsFirstPacket(t *testing.T) {
	tsrv, usrv := echoTCP(t), echoUDP(t)
	first := time.UnixMilli(1_000_000)
	var clock atomic.Int64
	clock.Store(first.UnixMilli())
	advance := func(context.Context) error {
		clock.Store(first.Add(time.Hour).UnixMilli())
		return nil
	}
	rec := &flowRecorder{}
	tr := flow.NewTracker(rec, flow.Options{UpdateInterval: time.Hour, Now: func() time.Time { return time.UnixMilli(clock.Load()) }})
	t.Cleanup(func() { tr.Close(flow.ReasonStop) })
	e := newEnv(t, Config{Flows: tr, Dialer: hookDialer{Dialer: loopbackDialer(allowAll), beforeTCP: advance, beforeUDP: advance}})

	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	roundTripTCP(t, c, "t")
	clock.Store(first.UnixMilli())
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, usrv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	udpRoundTrip(t, u, []byte("u"))
	opens := rec.ofKind(flow.KindOpen)
	if len(opens) != 2 {
		t.Fatalf("flow_open events = %+v, want 2", opens)
	}
	for _, o := range opens {
		if o.Ts != first.UnixMilli() {
			t.Errorf("flow_open proto %d ts = %d, want %d (first packet, before the dial)", o.Proto, o.Ts, first.UnixMilli())
		}
	}
}

func roundTripTCP(t *testing.T, c net.Conn, msg string) {
	t.Helper()
	if _, err := c.Write([]byte(msg)); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	got := make([]byte, len(msg))
	if _, err := io.ReadFull(c, got); err != nil || string(got) != msg {
		t.Fatalf("read (%q, %v)", got, err)
	}
}

// TestDialFailedFlow: a refused dial is flow_open + flow_close(dial_failed,
// refused) with the UID; so is a protection failure, with err "protect".
func TestDialFailedFlow(t *testing.T) {
	e, rec, _ := newFlowEnv(t, Config{}, time.Hour)
	dst := netip.AddrPortFrom(remoteV4, closedPort(t))
	if c, err := e.dialTCP(dst); err == nil {
		_ = c.Close()
		t.Fatal("dial to a closed port succeeded")
	}
	evs := rec.events()
	if len(evs) != 2 || evs[0].Kind != flow.KindOpen || evs[1].Kind != flow.KindClose {
		t.Fatalf("events = %+v, want flow_open + flow_close", evs)
	}
	if evs[0].UID != appUID || evs[0].Dst != dst || evs[1].Reason != flow.ReasonDialFailed || evs[1].Err != "refused" {
		t.Errorf("events = %+v", evs)
	}
	if !(evs[1].Ts >= evs[0].Ts) {
		t.Errorf("close ts %d before open ts %d", evs[1].Ts, evs[0].Ts)
	}

	deny := func(int) bool { return false }
	e2, rec2, _ := newFlowEnv(t, Config{Dialer: loopbackDialer(deny)}, time.Hour)
	if c, err := e2.dialTCP(dst); err == nil {
		_ = c.Close()
		t.Fatal("dial succeeded without protect")
	}
	u, err := e2.app.DialUDP(netip.AddrPortFrom(remoteV4, 9))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	if _, err := u.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "udp failure", 2*time.Second, func() bool { return len(rec2.ofKind(flow.KindClose)) == 2 })
	for _, cl := range rec2.ofKind(flow.KindClose) {
		if cl.Reason != flow.ReasonDialFailed || cl.Err != "protect" {
			t.Errorf("flow_close = %+v, want dial_failed/protect", cl)
		}
	}
}

// TestUDPFlowIdle: one flow per association, closed with idle and the
// totals.
func TestUDPFlowIdle(t *testing.T) {
	srv := echoUDP(t)
	e, rec, _ := newFlowEnv(t, Config{UDPIdleTimeout: 100 * time.Millisecond}, 20*time.Millisecond)
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	for range 10 {
		udpRoundTrip(t, u, []byte("0123456789"))
	}
	waitFor(t, "idle close", 3*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })
	if n := len(rec.ofKind(flow.KindOpen)); n != 1 {
		t.Errorf("%d flow_open for one association", n)
	}
	cl := rec.ofKind(flow.KindClose)[0]
	if cl.Reason != flow.ReasonIdle || cl.Up != 100 || cl.Down != 100 {
		t.Errorf("flow_close = %+v, want idle 100/100", cl)
	}
	if o := rec.ofKind(flow.KindOpen)[0]; o.Proto != flow.ProtoUDP || o.UID != appUID {
		t.Errorf("flow_open = %+v", o)
	}
}

// TestFlowCloseReasons: network_change from ResetUpstream, stop from Close,
// idle from the TCP sweeper, rst from an upstream reset.
func TestFlowCloseReasons(t *testing.T) {
	t.Run("network_change and stop", func(t *testing.T) {
		tsrv, usrv := echoTCP(t), echoUDP(t)
		e, rec, _ := newFlowEnv(t, Config{}, time.Hour)
		openBoth := func() (net.Conn, net.Conn) {
			c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
			if err != nil {
				t.Fatal(err)
			}
			roundTripTCP(t, c, "t")
			u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, usrv.Port()))
			if err != nil {
				t.Fatal(err)
			}
			udpRoundTrip(t, u, []byte("u"))
			return c, u
		}
		c1, u1 := openBoth()
		defer func() { _ = c1.Close(); _ = u1.Close() }()
		e.st.ResetUpstream()
		waitFor(t, "network_change closes", 2*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 2 })
		for _, cl := range rec.ofKind(flow.KindClose) {
			if cl.Reason != flow.ReasonNetworkChange {
				t.Errorf("flow_close = %+v, want network_change", cl)
			}
		}
		c2, u2 := openBoth()
		defer func() { _ = c2.Close(); _ = u2.Close() }()
		e.close()
		closes := rec.ofKind(flow.KindClose)
		if len(closes) != 4 {
			t.Fatalf("flow_close events = %+v, want 4", closes)
		}
		for _, cl := range closes[2:] {
			if cl.Reason != flow.ReasonStop {
				t.Errorf("flow_close = %+v, want stop", cl)
			}
			if cl.Up != 1 || cl.Down != 1 {
				t.Errorf("flow_close counters %d/%d, want 1/1", cl.Up, cl.Down)
			}
		}
	})
	t.Run("idle", func(t *testing.T) {
		srv := echoTCP(t)
		e, rec, _ := newFlowEnv(t, Config{TCPIdleTimeout: 100 * time.Millisecond, SweepInterval: 20 * time.Millisecond}, time.Hour)
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = c.Close() }()
		waitFor(t, "idle close", 3*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })
		if cl := rec.ofKind(flow.KindClose)[0]; cl.Reason != flow.ReasonIdle {
			t.Errorf("flow_close = %+v, want idle", cl)
		}
	})
	t.Run("rst", func(t *testing.T) {
		ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = ln.Close() }()
		go func() {
			c, err := ln.AcceptTCP()
			if err != nil {
				return
			}
			_, _ = c.Read(make([]byte, 16))
			_ = c.SetLinger(0)
			_ = c.Close() // RST
		}()
		e, rec, _ := newFlowEnv(t, Config{}, time.Hour)
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, uint16(ln.Addr().(*net.TCPAddr).Port)))
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = c.Close() }()
		if _, err := c.Write([]byte("hello")); err != nil {
			t.Fatal(err)
		}
		waitFor(t, "rst close", 3*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })
		if cl := rec.ofKind(flow.KindClose)[0]; cl.Reason != flow.ReasonRST || cl.Up != 5 {
			t.Errorf("flow_close = %+v, want rst with up 5", cl)
		}
	})
}

// TestDialCancelledByNetworkChange: a dial in progress when the network
// changes is reported with network_change, not dial_failed.
func TestDialCancelledByNetworkChange(t *testing.T) {
	e, rec, _ := newFlowEnv(t, Config{Dialer: blockingDialer{}}, time.Hour)
	done := make(chan error, 1)
	go func() {
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, 443))
		if err == nil {
			_ = c.Close()
		}
		done <- err
	}()
	waitFor(t, "dial started", 2*time.Second, func() bool { return dialing.Load() > 0 })
	e.st.ResetUpstream()
	if err := <-done; err == nil {
		t.Fatal("dial succeeded")
	}
	waitFor(t, "close", 2*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })
	if cl := rec.ofKind(flow.KindClose)[0]; cl.Reason != flow.ReasonNetworkChange || cl.Err != "" {
		t.Errorf("flow_close = %+v, want network_change", cl)
	}
}

var dialing atomic.Int32

// blockingDialer blocks every dial until its context is cancelled.
type blockingDialer struct{}

func (d blockingDialer) DialTCP(ctx context.Context, _ netip.AddrPort) (net.Conn, error) {
	dialing.Add(1)
	defer dialing.Add(-1)
	<-ctx.Done()
	return nil, ctx.Err()
}

func (d blockingDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.DialTCP(ctx, dst)
}
