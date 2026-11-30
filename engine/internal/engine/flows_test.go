// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"bytes"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
)

// eventsOf returns the events of flow id, in order.
func eventsOf(evs []map[string]any, id float64) []map[string]any {
	var out []map[string]any
	for _, ev := range evs {
		if ev["id"] == id {
			out = append(out, ev)
		}
	}
	return out
}

func assertAppSrc(t *testing.T, ev map[string]any, want netip.Addr) {
	t.Helper()
	ap, err := netip.ParseAddrPort(ev["src"].(string))
	if err != nil || ap.Addr() != want || ap.Port() == 0 {
		t.Errorf("src = %v, want %v:<port>", ev["src"], want)
	}
}

// TestFlowEventsOverTunFd: the JSON events of a TCP flow closed by FIN and
// of a UDP association closed by Stop, delivered before Stop returns.
func TestFlowEventsOverTunFd(t *testing.T) {
	ts, us := echoServers(t)
	ctrl := &fakeController{}
	h := newHarness(t, batchConfig(50), ctrl)

	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	roundTrip(t, c, "hello flows")
	_ = c.(interface{ CloseWrite() error }).CloseWrite()
	_, _ = io.Copy(io.Discard, c) // the echoed FIN
	_ = c.Close()

	u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	roundTrip(t, u, "dgram")
	waitUntil(t, "tcp flow_close", func() bool { return len(ofType(h.sink.snapshot(), "flow_close")) == 1 })

	stop(t, h.eng) // the UDP flow is closed with stop and delivered now
	evs := h.sink.snapshot()
	opens := ofType(evs, "flow_open")
	if len(opens) != 2 {
		t.Fatalf("flow_open events = %v, want 2", opens)
	}
	for _, o := range opens {
		if o["uid"] != float64(testUID) || o["domainSrc"] != "none" {
			t.Errorf("flow_open = %v", o)
		}
		assertAppSrc(t, o, netpair.AppV4)
		dst, err := netip.ParseAddrPort(o["dst"].(string))
		if err != nil || dst.Addr() != remote {
			t.Errorf("dst = %v", o["dst"])
		}
	}
	tcpEvs := eventsOf(evs, opens[0]["id"].(float64))
	last := tcpEvs[len(tcpEvs)-1]
	if opens[0]["proto"] != 6.0 || last["t"] != "flow_close" || last["reason"] != "fin" ||
		last["up"] != float64(len("hello flows")) || last["down"] != float64(len("hello flows")) {
		t.Errorf("tcp flow events = %v", tcpEvs)
	}
	udpEvs := eventsOf(evs, opens[1]["id"].(float64))
	last = udpEvs[len(udpEvs)-1]
	if opens[1]["proto"] != 17.0 || last["t"] != "flow_close" || last["reason"] != "stop" || last["up"] != 5.0 {
		t.Errorf("udp flow events = %v", udpEvs)
	}
	s := h.eng.Stats()
	if s.FlowsOpened != 2 || s.UIDUnknown != 0 || s.EventsDropped != 0 {
		t.Errorf("FlowsOpened/UIDUnknown/EventsDropped = %d/%d/%d, want 2/0/0", s.FlowsOpened, s.UIDUnknown, s.EventsDropped)
	}
	ctrl.mu.Lock()
	calls := append([]uidCall(nil), ctrl.uidCalls...)
	ctrl.mu.Unlock()
	if len(calls) != 2 || calls[0].proto != 6 || calls[1].proto != 17 {
		t.Errorf("OwnerUID calls = %+v, want one TCP and one UDP", calls)
	}
}

// TestStopClosesEveryFlowBeforeReturning: Stop emits flow_close(stop) for
// every open flow and delivers it before returning; no goroutine is left.
func TestStopClosesEveryFlowBeforeReturning(t *testing.T) {
	ts, us := echoServers(t)
	h := newHarness(t, batchConfig(10_000), &fakeController{uid: -1})
	var conns []io.Closer
	for range 3 {
		c, err := h.dial(ts.Port())
		if err != nil {
			t.Fatal(err)
		}
		roundTrip(t, c, "x")
		conns = append(conns, c)
	}
	for range 2 {
		u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
		if err != nil {
			t.Fatal(err)
		}
		roundTrip(t, u, "y")
		conns = append(conns, u)
	}
	// A transfer in progress during Stop. It starts after the UDP round
	// trips: the flood fills the fake TUN, and the app-side UDP writes
	// have no deadline.
	flood := conns[0].(net.Conn)
	flooding := make(chan struct{})
	go func() {
		defer close(flooding)
		_, _ = io.Copy(flood, zeroes{})
	}()
	waitUntil(t, "transfer", func() bool { return h.eng.Stats().BytesUp > 1000 })
	if n := len(h.sink.snapshot()); n != 0 {
		t.Fatalf("%d events before the 10 s batch interval", n)
	}
	stop(t, h.eng)
	evs := h.sink.snapshot()
	opens, closes := ofType(evs, "flow_open"), ofType(evs, "flow_close")
	if len(opens) != 5 || len(closes) != 5 {
		t.Fatalf("after Stop: %d flow_open, %d flow_close, want 5 and 5", len(opens), len(closes))
	}
	for _, cl := range closes {
		if cl["reason"] != "stop" {
			t.Errorf("flow_close = %v, want stop", cl)
		}
	}
	if s := h.eng.Stats(); s.UIDUnknown != 5 {
		t.Errorf("UIDUnknown = %d, want 5", s.UIDUnknown)
	}
	// gonet does not wake a blocked Write on Close: a deadline does.
	_ = flood.SetWriteDeadline(time.Now())
	<-flooding
	h.cleanup()
	for _, c := range conns {
		_ = c.Close()
	}
	ts.Close()
	us.Close()
	goleak.VerifyNone(t)
}

// TestFatalStopClosesFlowsWithStop: after a fatal TUN error the engine
// stops by itself and closes the open flows with stop (ADR-063 point 4),
// delivered with the engine_error before Done.
func TestFatalStopClosesFlowsWithStop(t *testing.T) {
	ts, us := echoServers(t)
	h := newHarness(t, batchConfig(10_000), &fakeController{})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	roundTrip(t, c, "x")
	u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	roundTrip(t, u, "y")
	if err := unix.Shutdown(h.appFd, unix.SHUT_RDWR); err != nil {
		t.Fatal(err)
	}
	select {
	case <-h.eng.Done():
	case <-time.After(5 * time.Second):
		t.Fatal("engine did not stop after a TUN failure")
	}
	evs := h.sink.snapshot()
	if len(ofType(evs, "engine_error")) != 1 {
		t.Errorf("events = %v, want one engine_error", evs)
	}
	closes := ofType(evs, "flow_close")
	if len(closes) != 2 {
		t.Fatalf("flow_close events = %v, want 2", closes)
	}
	for _, cl := range closes {
		if cl["reason"] != "stop" {
			t.Errorf("flow_close = %v, want stop", cl)
		}
	}
}

type zeroes struct{}

func (zeroes) Read(p []byte) (int, error) {
	clear(p)
	return len(p), nil
}

// TestBackpressureDoesNotStallForwarding: while OnEvents is blocked, a TCP
// transfer runs to completion and its many updates merge into one queued
// event; once the sink resumes it gets every event of the flow, the close
// last with the full counters.
func TestBackpressureDoesNotStallForwarding(t *testing.T) {
	const size = 4 << 20
	ts, _ := echoServers(t)
	cfg := batchConfig(50)
	cfg.FlowUpdateIntervalMs = MinFlowUpdateIntervalMs
	gs := &gateSink{gate: make(chan struct{}), entered: make(chan struct{}, 1)}
	h := newHarnessSink(t, cfg, &fakeController{}, gs)
	// Below the 1 s minimum of the config, so that the transfer produces
	// several updates to merge.
	h.eng.flows.SetUpdateInterval(time.Millisecond)
	released := false
	release := func() {
		if !released {
			released = true
			close(gs.gate)
		}
	}
	defer release()

	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	select {
	case <-gs.entered: // OnEvents is now blocked with the flow_open
	case <-time.After(3 * time.Second):
		t.Fatal("no OnEvents call")
	}
	done := make(chan error, 1)
	go func() {
		_, err := io.Copy(c, io.LimitReader(zeroes{}, size))
		if err == nil {
			err = c.(interface{ CloseWrite() error }).CloseWrite()
		}
		done <- err
	}()
	_ = c.SetReadDeadline(time.Now().Add(20 * time.Second))
	n, err := io.Copy(io.Discard, c)
	if err != nil || n != size {
		t.Fatalf("echo with a blocked sink: %d bytes, %v", n, err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if got := len(gs.all()); got != 0 {
		t.Fatalf("%d events delivered while the sink was blocked", got)
	}
	// Queued: one merged flow_update and, if the flow has ended, its
	// flow_close (the flow_open is in the blocked payload).
	if w, p := h.eng.flows.Wakeups(), h.eng.events.pending(); w < 2 || p > 2 {
		t.Errorf("%d update periods during the transfer left %d queued events, want >= 2 periods and <= 2 events", w, p)
	}
	release()
	stop(t, h.eng)
	evs := gs.all()
	if len(evs) == 0 || evs[0]["t"] != "flow_open" {
		t.Fatalf("events = %v", evs)
	}
	flowEvs := eventsOf(evs, evs[0]["id"].(float64))
	last := flowEvs[len(flowEvs)-1]
	if last["t"] != "flow_close" || last["reason"] != "fin" || last["up"] != float64(size) || last["down"] != float64(size) {
		t.Errorf("last event = %v, want flow_close fin %d/%d", last, size, size)
	}
	if d := h.eng.Stats().EventsDropped; d != 0 {
		t.Errorf("EventsDropped = %d", d)
	}
}

// TestEventsDroppedInStats: events beyond the queue limit are counted in
// Stats.eventsDropped and reported by events_dropped at the head of the
// next payload.
func TestEventsDroppedInStats(t *testing.T) {
	gs := &gateSink{}
	h := newHarnessSink(t, batchConfig(10_000), &fakeController{}, gs)
	h.eng.events.mu.Lock()
	h.eng.events.limit = 2
	h.eng.events.mu.Unlock()
	for range 3 {
		if c, err := h.dial(closedPort(t)); err == nil {
			_ = c.Close()
		}
	}
	// Three failed dials: six events, two queued (no payload before the
	// 10 s interval), four dropped.
	if s := h.eng.Stats(); s.EventsDropped != 4 || s.FlowsOpened != 3 {
		t.Errorf("EventsDropped/FlowsOpened = %d/%d, want 4/3", s.EventsDropped, s.FlowsOpened)
	}
	stop(t, h.eng)
	evs := gs.all()
	if len(evs) != 3 || evs[0]["t"] != "events_dropped" || evs[0]["n"] != 4.0 {
		t.Errorf("events = %v, want events_dropped (n=4) and the first failed flow", evs)
	}
}

func TestEngineUpdateConfig(t *testing.T) {
	h := newHarness(t, DefaultConfig(), &fakeController{})
	if err := h.eng.UpdateConfig(`{"dnsServers": ["192.0.2.1", "fe80::1%wlan0"], "flowUpdateIntervalMs": 2000, "mtu": 9000}`); err != nil {
		t.Fatalf("UpdateConfig: %v", err)
	}
	got := h.eng.Config()
	if got.FlowUpdateIntervalMs != 2000 || len(got.DNSServers) != 2 || got.MTU != DefaultMTU {
		t.Errorf("config after update = %+v", got)
	}
	err := h.eng.UpdateConfig(`{"flowUpdateIntervalMs": 1}`)
	if !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("invalid update: err = %v", err)
	}
	if !h.eng.Config().Equal(got) {
		t.Error("an invalid update changed the config")
	}
	if strings.Contains(h.logs.String(), "192.0.2.1") {
		t.Error("the DNS servers were logged")
	}
	stop(t, h.eng)
	if err := h.eng.UpdateConfig(`{"flowUpdateIntervalMs": 1}`); err != nil {
		t.Errorf("UpdateConfig after Stop = %v, want nil", err)
	}
}

// TestNoWakeupsAtRest: with flows open but idle, neither the update timer
// nor the batcher runs.
func TestNoWakeupsAtRest(t *testing.T) {
	ts, _ := echoServers(t)
	cfg := batchConfig(50)
	cfg.FlowUpdateIntervalMs = MinFlowUpdateIntervalMs
	h := newHarness(t, cfg, &fakeController{})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	roundTrip(t, c, "once")
	// The open and the update of the first second go out, then nothing.
	waitUntil(t, "first update", func() bool { return len(ofType(h.sink.snapshot(), "flow_update")) == 1 })
	time.Sleep(200 * time.Millisecond)
	wakeups, batchWakeups := h.eng.flows.Wakeups(), h.eng.events.wakeups.Load()
	time.Sleep(2500 * time.Millisecond)
	if w, b := h.eng.flows.Wakeups(), h.eng.events.wakeups.Load(); w != wakeups || b != batchWakeups {
		t.Errorf("at rest: update timer %d -> %d, batch timer %d -> %d", wakeups, w, batchWakeups, b)
	}
}

func TestEventPayloadsAreJSONArrays(t *testing.T) {
	gs := &gateSink{}
	h := newHarnessSink(t, batchConfig(50), &fakeController{}, gs)
	for range 3 {
		if c, err := h.dial(closedPort(t)); err == nil {
			_ = c.Close()
		}
	}
	stop(t, h.eng)
	// gateSink panics on invalid JSON; check the content too.
	evs := gs.all()
	if len(evs) != 6 {
		t.Fatalf("events = %v, want 3 failed flows", evs)
	}
	var buf bytes.Buffer
	for _, ev := range ofType(evs, "flow_close") {
		buf.WriteString(ev["err"].(string))
	}
	if buf.String() != "refusedrefusedrefused" {
		t.Errorf("errs = %q", buf.String())
	}
}
