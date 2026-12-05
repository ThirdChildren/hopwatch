// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/netip"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/link/fdbased"

	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

var remote = netip.MustParseAddr("198.51.100.10")

type fakeController struct {
	mu    sync.Mutex
	calls int
	deny  bool
	// uid is returned by OwnerUID (0 means testUID); uidCalls records the
	// calls.
	uid      int
	uidCalls []uidCall
}

type uidCall struct {
	proto    int
	src, dst netip.AddrPort
}

func (c *fakeController) Protect(int) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.calls++
	return !c.deny
}

func (c *fakeController) OwnerUID(proto int, src, dst netip.AddrPort) int {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.uidCalls = append(c.uidCalls, uidCall{proto, src, dst})
	if c.uid == 0 {
		return testUID
	}
	return c.uid
}

const testUID = 10234

type sink struct {
	mu     sync.Mutex
	events []map[string]any
	got    chan struct{}
}

func newSink() *sink { return &sink{got: make(chan struct{}, 64)} }

func (s *sink) OnEvents(payload []byte) {
	var evs []map[string]any
	if err := json.Unmarshal(payload, &evs); err != nil {
		panic("invalid event payload: " + err.Error())
	}
	s.mu.Lock()
	s.events = append(s.events, evs...)
	s.mu.Unlock()
	select {
	case s.got <- struct{}{}:
	default:
	}
}

func (s *sink) snapshot() []map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]map[string]any(nil), s.events...)
}

// logBuffer captures the engine logs (all levels) for inspection.
type logBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (l *logBuffer) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.Write(p)
}

func (l *logBuffer) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.String()
}

// harness runs the engine on one end of a SOCK_SEQPACKET socket pair (the
// fake TUN) and an app gVisor stack on fdbased on the other end.
type harness struct {
	t      *testing.T
	eng    *Engine
	app    *netpair.App
	appFd  int
	ctrl   *fakeController
	sink   *sink
	logs   *logBuffer
	closed chan tcpip.Error // app side link closed (engine closed its fd)
}

func newHarness(t *testing.T, cfg Config, ctrl *fakeController) *harness {
	t.Helper()
	return newHarnessSink(t, cfg, ctrl, nil)
}

// newHarnessSink is newHarness with another event sink (h.sink then stays
// empty).
func newHarnessSink(t *testing.T, cfg Config, ctrl *fakeController, es EventSink) *harness {
	t.Helper()
	return newHarnessGeo(t, cfg, ctrl, es, nil)
}

// newHarnessGeo is newHarnessSink with a GeoIP registry (nil: an empty
// one, so that the tests do not depend on the process registry).
func newHarnessGeo(t *testing.T, cfg Config, ctrl *fakeController, es EventSink, reg *geo.Registry) *harness {
	t.Helper()
	return newHarnessOpts(t, cfg, ctrl, es, options{geo: reg})
}

// newHarnessOpts is newHarnessGeo with test options: a nil opts.geo is an
// empty registry, a nil opts.dialer redirects every dial to loopback on the
// same port.
func newHarnessOpts(t *testing.T, cfg Config, ctrl *fakeController, es EventSink, opts options) *harness {
	t.Helper()
	if opts.geo == nil {
		opts.geo = geo.NewRegistry(nil)
	}
	if opts.dialer == nil {
		opts.dialer = func(p upstream.ProtectFunc) upstream.Dialer {
			return netpair.RedirectDialer{Inner: upstream.NewDirect(p), Map: netpair.ToLoopbackPort}
		}
	}
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	h := &harness{t: t, appFd: fds[1], ctrl: ctrl, sink: newSink(), logs: &logBuffer{}, closed: make(chan tcpip.Error, 1)}
	logger := slog.New(slog.NewTextHandler(h.logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	if es == nil {
		es = h.sink
	}
	opts.logger = logger
	eng, err := start(cfg, fds[0], ctrl, es, opts)
	if err != nil {
		_ = unix.Close(fds[1])
		t.Fatalf("start: %v", err)
	}
	h.eng = eng
	link, err := fdbased.New(&fdbased.Options{
		FDs: []int{fds[1]}, MTU: uint32(cfg.MTU), ProcessorsPerChannel: 1,
		ClosedFunc: func(err tcpip.Error) {
			select {
			case h.closed <- err:
			default:
			}
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	app, err := netpair.NewApp(link)
	if err != nil {
		t.Fatal(err)
	}
	h.app = app
	t.Cleanup(h.cleanup)
	return h
}

// stop calls Stop and, if it times out, fails with the stacks of every
// goroutine so that a teardown deadlock can be diagnosed from a CI log.
func stop(t testing.TB, e *Engine) {
	t.Helper()
	if err := e.Stop(); err != nil {
		buf := make([]byte, 1<<20)
		buf = buf[:runtime.Stack(buf, true)]
		t.Fatalf("Stop: %v\n--- goroutines ---\n%s", err, buf)
	}
}

func (h *harness) cleanup() {
	if h.t.Failed() {
		_ = h.eng.Stop()
	} else {
		stop(h.t, h.eng)
	}
	h.app.Close()
	_ = unix.Close(h.appFd)
}

func (h *harness) dial(port uint16) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return h.app.DialTCP(ctx, netip.AddrPortFrom(remote, port))
}

func echoServers(t *testing.T) (*netpair.EchoTCP, *netpair.EchoUDP) {
	t.Helper()
	ts, err := netpair.NewEchoTCP()
	if err != nil {
		t.Fatal(err)
	}
	us, err := netpair.NewEchoUDP()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ts.Close(); us.Close() })
	return ts, us
}

func roundTrip(t *testing.T, c net.Conn, msg string) {
	t.Helper()
	if _, err := c.Write([]byte(msg)); err != nil {
		t.Fatalf("write: %v", err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	got := make([]byte, len(msg))
	if _, err := io.ReadFull(c, got); err != nil || string(got) != msg {
		t.Fatalf("read (%q, %v), want %q", got, err, msg)
	}
}

func TestEngineForwardsOverTunFd(t *testing.T) {
	ts, us := echoServers(t)
	h := newHarness(t, DefaultConfig(), &fakeController{})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer func() { _ = c.Close() }()
	roundTrip(t, c, "hello over the tun fd")

	u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	roundTrip(t, u, "datagram")

	// The forwarders count the bytes after writing them, so the echo can
	// come back before the upstream bytes are counted: wait for them.
	want := int64(len("hello over the tun fd") + len("datagram"))
	waitUntil(t, "byte counters", func() bool {
		s := h.eng.Stats()
		return s.BytesUp == want && s.BytesDown == want
	})
	s := h.eng.Stats()
	if s.TCPOpened != 1 || s.TCPActive != 1 || s.UDPOpened != 1 || s.UDPActive != 1 {
		t.Errorf("Stats = %+v, want one active TCP flow and one UDP association", s)
	}
	if s.BytesUp != int64(len("hello over the tun fd")+len("datagram")) || s.BytesDown != s.BytesUp {
		t.Errorf("BytesUp/Down = %d/%d", s.BytesUp, s.BytesDown)
	}
	h.ctrl.mu.Lock()
	calls := h.ctrl.calls
	h.ctrl.mu.Unlock()
	if calls != 2 {
		t.Errorf("Protect calls = %d, want 2 (one per upstream socket)", calls)
	}
	if !h.eng.Running() {
		t.Error("Running() = false")
	}
	if s.Goroutines < 1 || s.GoHeapBytes <= 0 {
		t.Errorf("Goroutines/GoHeapBytes = %d/%d, want > 0", s.Goroutines, s.GoHeapBytes)
	}
}

// TestStopClosesFdAndGoroutines: Stop with an active TCP transfer and an
// open UDP association ends every goroutine and closes the TUN fd.
func TestStopClosesFdAndGoroutines(t *testing.T) {
	ts, us := echoServers(t)
	h := newHarness(t, DefaultConfig(), &fakeController{})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	go func() { _, _ = io.Copy(c, bytes.NewReader(make([]byte, 8<<20))) }()
	go func() { _, _ = io.Copy(io.Discard, c) }()
	u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	roundTrip(t, u, "open")

	start := time.Now()
	stop(t, h.eng)
	t.Logf("Stop took %v", time.Since(start))
	if h.eng.Running() {
		t.Error("Running() = true after Stop")
	}
	select {
	case <-h.closed: // the app side read EOF: the engine closed its fd
	case <-time.After(2 * time.Second):
		t.Fatal("TUN fd not closed by Stop")
	}
	if err := h.eng.Stop(); err != nil {
		t.Errorf("second Stop = %v, want nil", err)
	}
	if s := h.eng.Stats(); s.TCPActive != 0 || s.UDPActive != 0 {
		t.Errorf("after Stop: TCPActive %d, UDPActive %d", s.TCPActive, s.UDPActive)
	}
	// The end of the read loop is logged at info during a stop too, with
	// the state of the fd (healthy).
	if !strings.Contains(h.logs.String(), `level=INFO msg="tun read loop ended" code=tun_read cause=none errno=none stopping=true`) {
		t.Errorf("no info line for the end of the TUN read loop:\n%s", h.logs.String())
	}
	h.cleanup()
	_ = c.Close()
	_ = u.Close()
	ts.Close()
	us.Close()
	goleak.VerifyNone(t)
}

// TestTunFailureIsFatal: when the TUN goes away the engine reports a fatal
// engine_error and stops by itself.
func TestTunFailureIsFatal(t *testing.T) {
	h := newHarness(t, batchConfig(10_000), &fakeController{})
	if err := unix.Shutdown(h.appFd, unix.SHUT_RDWR); err != nil {
		t.Fatal(err)
	}
	select {
	case <-h.eng.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("engine did not stop after a TUN failure")
	}
	if h.eng.Running() {
		t.Error("Running() = true after a fatal error")
	}
	evs := h.sink.snapshot()
	if len(evs) != 1 {
		t.Fatalf("events = %v, want one engine_error", evs)
	}
	ev := evs[0]
	if ev["t"] != "engine_error" || ev["code"] != CodeTunRead || ev["fatal"] != true {
		t.Errorf("event = %v, want engine_error tun_read fatal", ev)
	}
	if ts, ok := ev["ts"].(float64); !ok || ts < float64(time.Now().Add(-time.Minute).UnixMilli()) {
		t.Errorf("event ts = %v, want ms since the epoch", ev["ts"])
	}
	if err := h.eng.Stop(); err != nil {
		t.Errorf("Stop after a fatal error = %v, want nil", err)
	}
	// The cause is logged at info, without addresses.
	if !strings.Contains(h.logs.String(), `level=INFO msg="tun read loop ended" code=tun_read cause=eof errno=none stopping=false`) {
		t.Errorf("no info line with the cause of the TUN failure:\n%s", h.logs.String())
	}
}

func TestNetworkChangedResetsFlows(t *testing.T) {
	ts, us := echoServers(t)
	h := newHarness(t, DefaultConfig(), &fakeController{})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	roundTrip(t, c, "before")
	u, err := h.app.DialUDP(netip.AddrPortFrom(remote, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	roundTrip(t, u, "before")

	h.eng.NetworkChanged()

	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.Read(make([]byte, 1)); err == nil || err == io.EOF {
		t.Fatalf("read after NetworkChanged = %v, want a reset", err)
	} else if ne, ok := err.(net.Error); ok && ne.Timeout() {
		t.Fatal("no RST after NetworkChanged")
	}
	deadline := time.Now().Add(2 * time.Second)
	for s := h.eng.Stats(); s.TCPActive != 0 || s.UDPActive != 0; s = h.eng.Stats() {
		if time.Now().After(deadline) {
			t.Fatalf("flows still active after NetworkChanged: %+v", s)
		}
		time.Sleep(5 * time.Millisecond)
	}
	roundTrip(t, u, "after") // a new association on the new network
	if got := h.eng.Stats().NetworkChanges; got != 1 {
		t.Errorf("NetworkChanges = %d, want 1", got)
	}
}

func TestProtectRefusedIsReportedOnce(t *testing.T) {
	h := newHarness(t, batchConfig(50), &fakeController{deny: true})
	for range 3 {
		if c, err := h.dial(closedPort(t)); err == nil {
			_ = c.Close()
			t.Fatal("dial succeeded although Protect is refused")
		}
	}
	if got := h.eng.Stats().ProtectErrors; got != 3 {
		t.Errorf("ProtectErrors = %d, want 3", got)
	}
	select {
	case <-h.sink.got:
	case <-time.After(2 * time.Second):
		t.Fatal("no event delivered")
	}
	evs := ofType(h.sink.snapshot(), "engine_error")
	if len(evs) != 1 || evs[0]["code"] != CodeProtect || evs[0]["fatal"] != false {
		t.Errorf("events = %v, want a single non-fatal protect error", evs)
	}
	// Every refused socket is a failed flow with err "protect".
	closes := ofType(h.sink.snapshot(), "flow_close")
	if len(closes) != 3 {
		t.Fatalf("flow_close events = %v, want 3", closes)
	}
	for _, ev := range closes {
		if ev["reason"] != "dial_failed" || ev["err"] != "protect" {
			t.Errorf("flow_close = %v, want dial_failed/protect", ev)
		}
	}
}

// ofType returns the events with field t equal to typ.
func ofType(evs []map[string]any, typ string) []map[string]any {
	var out []map[string]any
	for _, ev := range evs {
		if ev["t"] == typ {
			out = append(out, ev)
		}
	}
	return out
}

// batchConfig is the default configuration with another batch interval.
func batchConfig(ms int) Config {
	c := DefaultConfig()
	c.BatchIntervalMs = ms
	return c
}

func closedPort(t *testing.T) uint16 {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := ln.Addr().(*net.TCPAddr).AddrPort().Port()
	_ = ln.Close()
	return p
}

var (
	ipv4RE = regexp.MustCompile(`\b\d{1,3}(\.\d{1,3}){3}\b`)
	ipv6RE = regexp.MustCompile(`(?i)\b[0-9a-f]{1,4}(:[0-9a-f]{0,4}){2,7}\b`)
)

// TestWarnLogsHaveNoAddresses: at warn and above the logs never contain IP
// addresses nor the names asked to the fake DNS (M1-P5b): ports and
// domains only appear next to them, at debug level.
func TestWarnLogsHaveNoAddresses(t *testing.T) {
	ts, _ := echoServers(t)
	ctrl := &fakeController{}
	cfg := DefaultConfig()
	// Fake DNS relaying to a closed loopback port: SERVFAIL, then a
	// protection failure.
	cfg.FakeDNS = "10.111.222.2"
	cfg.DNSServers = []string{"192.0.2.53"}
	dead := closedPort(t)
	h := newHarnessOpts(t, cfg, ctrl, nil, options{dialer: func(p upstream.ProtectFunc) upstream.Dialer {
		return netpair.RedirectDialer{Inner: upstream.NewDirect(p), Map: func(dst netip.AddrPort) netip.AddrPort {
			if dst.Port() == 53 {
				dst = netip.AddrPortFrom(dst.Addr(), dead)
			}
			return netpair.ToLoopbackPort(dst)
		}}
	}})
	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	roundTrip(t, c, "x")
	_ = c.Close()
	h.dnsQuery(t, 1)
	_, _ = h.dial(closedPort(t)) // dial error
	ctrl.mu.Lock()
	ctrl.deny = true
	ctrl.mu.Unlock()
	_, _ = h.dial(ts.Port()) // protect error
	h.dnsQuery(t, 2)
	h.eng.NetworkChanged()
	if err := h.eng.Stop(); err != nil {
		t.Fatal(err)
	}
	logs := h.logs.String()
	if !strings.Contains(logs, "level=DEBUG") || !strings.Contains(logs, "level=WARN") {
		t.Fatalf("expected debug and warn lines in the logs:\n%s", logs)
	}
	for _, line := range strings.Split(logs, "\n") {
		if !strings.Contains(line, "level=WARN") && !strings.Contains(line, "level=ERROR") {
			continue
		}
		if ipv4RE.MatchString(line) || ipv6RE.MatchString(line) || strings.Contains(line, "dst=") || strings.Contains(line, "example.org") {
			t.Errorf("warn/error log line leaks an address: %s", line)
		}
	}
}

// TestStartClosesFdOnError covers the ownership rule on the error paths.
func TestStartClosesFdOnError(t *testing.T) {
	for _, tc := range []struct {
		name string
		cfg  Config
		c    Controller
		s    EventSink
	}{
		{"invalid config", Config{MTU: 10, LogLevel: "warn", BatchIntervalMs: 500}, &fakeController{}, newSink()},
		{"nil controller", DefaultConfig(), nil, newSink()},
		{"nil sink", DefaultConfig(), &fakeController{}, nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET|unix.SOCK_CLOEXEC, 0)
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = unix.Close(fds[1]) }()
			if e, err := Start(tc.cfg, fds[0], tc.c, tc.s); err == nil {
				_ = e.Stop()
				t.Fatal("Start succeeded")
			}
			_ = unix.SetNonblock(fds[1], true)
			if n, err := unix.Read(fds[1], make([]byte, 1)); n != 0 || err != nil {
				t.Errorf("fd still open: read on peer = (%d, %v)", n, err)
			}
		})
	}
}
