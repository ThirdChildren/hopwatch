// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
	"github.com/ThirdChildren/hopwatch/engine/internal/stack"
	"github.com/ThirdChildren/hopwatch/engine/internal/tun"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// StopTimeout bounds Stop: after it, Stop returns an error and the
// remaining teardown continues in the background.
const StopTimeout = 3 * time.Second

// ErrStopTimeout is wrapped by Stop when the goroutines did not all exit
// within StopTimeout.
var ErrStopTimeout = errors.New("engine did not stop in time")

// Controller is the part of the platform the engine calls back
// (VpnService). Protect is called before connect() on every outbound
// socket. OwnerUID resolves the app owning a flow (proto 6 or 17, src =
// app side on the TUN, dst = destination), -1 if unknown; the engine calls
// it once per flow, never on the packet path (ADR-041).
type Controller interface {
	Protect(fd int) bool
	OwnerUID(proto int, src, dst netip.AddrPort) int
}

// Engine is a running engine instance: TUN, gVisor stack and forwarders.
type Engine struct {
	log     *slog.Logger
	cnt     stack.Counters
	started time.Time

	// cfgMu guards cfg, which UpdateConfig changes.
	cfgMu sync.Mutex
	cfg   Config

	dev    *tun.Device
	st     *stack.Stack
	events *batcher
	flows  *flow.Tracker
	geo    *geo.Registry
	// dns serves the fake DNS (ADR-039) through dnsSel, which forwards
	// in clear text (dnsNet) or over DoT (dot, ADR-051); all nil when
	// fakeDns is off.
	dns    *dns.Relay
	dnsSel *dns.Selector
	dnsNet *dns.NetworkForwarder
	dot    *dns.DoTForwarder
	// names observes the DNS responses, of the fake DNS and passive
	// (M1-P5b): IP->name cache, ECH public names of the run and known
	// fronts (ADR-075), dns events. Always set, also with the fake DNS
	// off.
	names *dns.Observer

	protectReported atomic.Bool
	stopping        atomic.Bool
	stopOnce        sync.Once
	done            chan struct{}
	stopErr         error
}

// options are test hooks; production code uses the zero value.
type options struct {
	// dialer replaces the direct dialer (tests redirect to loopback). It
	// receives the protect function the direct dialer would use.
	dialer func(upstream.ProtectFunc) upstream.Dialer
	logger *slog.Logger
	// geo replaces the process registry of the GeoIP databases.
	geo *geo.Registry
	// dnsTimeout replaces dns.DefaultServerTimeout.
	dnsTimeout time.Duration
	// dotRoots replaces the system trust anchors of the DoT resolver.
	dotRoots func() *dns.RootStore
	// dotConnectTimeout, dotQueryTimeout and dotIdleTimeout replace the
	// DoT defaults.
	dotConnectTimeout, dotQueryTimeout, dotIdleTimeout time.Duration
}

// Start takes ownership of tunFd (closing it on every error path), sets up
// the stack and the forwarders and returns without blocking.
func Start(cfg Config, tunFd int, c Controller, sink EventSink) (*Engine, error) {
	return start(cfg, tunFd, c, sink, options{})
}

func start(cfg Config, tunFd int, c Controller, sink EventSink, opts options) (*Engine, error) {
	if c == nil || sink == nil {
		if tunFd >= 0 {
			_ = closeFd(tunFd)
		}
		return nil, errors.New("engine: nil Controller or EventSink")
	}
	if err := cfg.Validate(); err != nil {
		if tunFd >= 0 {
			_ = closeFd(tunFd)
		}
		return nil, err
	}
	log := opts.logger
	if log == nil {
		log = slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: cfg.SlogLevel()}))
	}
	e := &Engine{cfg: cfg, log: log, started: time.Now(), done: make(chan struct{}), geo: opts.geo}
	if e.geo == nil {
		e.geo = geo.Default()
	}
	e.events = newBatcher(sink, time.Duration(cfg.BatchIntervalMs)*time.Millisecond, log)
	e.flows = flow.NewTracker(e.events, flow.Options{
		UpdateInterval: time.Duration(cfg.FlowUpdateIntervalMs) * time.Millisecond,
		Logger:         log,
		Geo:            flowGeo(e.geo),
	})

	dev, err := tun.New(tunFd, uint32(cfg.MTU), e.onTunClosed)
	if err != nil {
		e.flows.Close(flow.ReasonStop)
		e.events.close()
		return nil, fmt.Errorf("engine: %w", err)
	}
	e.dev = dev

	protect := func(fd int) bool {
		if c.Protect(fd) {
			return true
		}
		// Counted per socket in protectErrors; reported once per run.
		if e.protectReported.CompareAndSwap(false, true) {
			e.events.emitError(CodeProtect, false, "socket protection refused by the platform")
		}
		return false
	}
	var dialer upstream.Dialer
	if opts.dialer != nil {
		dialer = opts.dialer(protect)
	} else {
		dialer = upstream.NewDirect(protect)
	}

	ownerUID := func(proto int, src, dst netip.AddrPort) int32 {
		return clampUID(c.OwnerUID(proto, src, dst))
	}
	// The cache, the set of the run and the fronts live as long as this
	// run; the curated fronts and echFronts hold with the fake DNS off
	// too, and the passive observation needs no fake DNS.
	e.names = dns.NewObserver(dns.ObserverConfig{
		Cache:    dns.NewCache(0, nil),
		ECHNames: dns.NewECHNames(0, nil),
		Fronts:   dns.NewFronts(cfg.ECHFronts),
		Emit:     e.events.emitDNS,
		Logger:   log,
		OnPanic:  e.onPanic,
	})

	var fakeDNS netip.Addr
	if cfg.FakeDNS != "" {
		fakeDNS, _ = ParseFakeDNS(cfg.FakeDNS) // validated above
		e.dnsNet = dns.NewNetworkForwarder(dialer, opts.dnsTimeout, e.cnt.CountDialError)
		// The DoT forwarder shares the dialer: its sockets are protected
		// like every other one, and it never dials on its own (ADR-047).
		// The initial resolver is set here, so that the start emits no
		// dns_upstream event (only changes do).
		var srv *dns.DoTServer
		if cfg.DNSUpstream == DNSUpstreamDoT {
			srv = cfg.dotServer()
		}
		e.dot = dns.NewDoTForwarder(dns.DoTOptions{
			Dialer:         dialer,
			Server:         srv,
			Roots:          opts.dotRoots,
			ConnectTimeout: opts.dotConnectTimeout,
			QueryTimeout:   opts.dotQueryTimeout,
			IdleTimeout:    opts.dotIdleTimeout,
			OnDialError:    e.cnt.CountDialError,
			OnState:        e.events.emitDNSUpstream,
			Logger:         log,
		})
		e.dnsSel, err = dns.NewSelector(e.dnsNet, e.dot)
		if err == nil {
			e.applyDNS(cfg)
			e.dns, err = dns.NewRelay(dns.Config{
				Forwarder: e.dnsSel,
				Observer:  e.names,
				OwnerUID:  ownerUID,
				Logger:    log,
				OnPanic:   e.onPanic,
			})
		}
		if err != nil {
			e.dot.Close()
			_ = dev.Close()
			e.flows.Close(flow.ReasonStop)
			e.events.close()
			return nil, fmt.Errorf("engine: %w", err)
		}
	}

	st, err := stack.New(stack.Config{
		Link:         dev.LinkEndpoint(),
		Dialer:       dialer,
		Counters:     &e.cnt,
		Logger:       log,
		OnPanic:      e.onPanic,
		OnWriteError: e.onTunWriteError,
		Flows:        e.flows,
		FakeDNS:      fakeDNS,
		DNS:          e.dns,
		Names:        e.names,
		OwnerUID:     ownerUID,
	})
	if err != nil {
		if e.dot != nil {
			e.dot.Close()
		}
		_ = dev.Close()
		e.flows.Close(flow.ReasonStop)
		e.events.close()
		return nil, fmt.Errorf("engine: %w", err)
	}
	e.st = st
	log.Info("engine started", "mtu", cfg.MTU, "flowUpdateIntervalMs", cfg.FlowUpdateIntervalMs,
		"fakeDns", fakeDNS.IsValid(), "dnsServers", len(cfg.DNSServers),
		"dnsUpstream", cfg.DNSUpstream, "dnsFallback", cfg.DNSFallback)
	return e, nil
}

// applyDNS configures the forwarders of the fake DNS from cfg. Switching
// to DoT sets the resolver before the mode; switching away from it sets
// the mode first, then turns the resolver off (closing its connections).
// A new resolver closes the connections to the previous one.
func (e *Engine) applyDNS(cfg Config) {
	if e.dnsSel == nil {
		return
	}
	e.dnsNet.SetServers(cfg.dnsServerAddrs())
	fallback := cfg.DNSFallback == DNSFallbackNetwork
	if cfg.DNSUpstream == DNSUpstreamDoT {
		e.dot.SetServer(cfg.dotServer())
		e.dnsSel.SetMode(true, fallback)
		return
	}
	e.dnsSel.SetMode(false, fallback)
	e.dot.SetServer(nil)
}

// clampUID maps an out-of-range answer of OwnerUID to -1 (unknown).
func clampUID(uid int) int32 {
	if uid < 0 || uid > 1<<31-1 {
		return flow.UnknownUID
	}
	return int32(uid)
}

// onTunClosed runs on the link dispatcher goroutine when the TUN read loop
// ends. During Stop that is expected; otherwise the TUN is gone: report a
// fatal error and stop. It must not block (the stack waits for it).
//
// The cause is logged at info in both cases (ADR-047), so that a TUN that
// fails while the app is stopping the VPN (e.g. after a revocation) is
// still visible. The line holds no address.
func (e *Engine) onTunClosed(end tun.ReadEnd) {
	stopping := e.stopping.Load()
	attrs := []any{"code", CodeTunRead, "cause", end.Cause, "errno", errnoName(end.Errno), "stopping", stopping}
	if end.Err != nil {
		attrs = append(attrs, "tcpip", end.Err.String())
	}
	e.log.Info("tun read loop ended", attrs...)
	if stopping {
		return
	}
	e.fatal(CodeTunRead, "reading from the TUN failed")
}

// errnoName returns the symbolic name of errno (EIO, EBADFD...), "none"
// for 0.
func errnoName(errno unix.Errno) string {
	if errno == 0 {
		return "none"
	}
	if name := unix.ErrnoName(errno); name != "" {
		return name
	}
	return strconv.Itoa(int(errno))
}

func (e *Engine) onTunWriteError(tcpip.Error) {
	e.fatal(CodeTunWrite, "writing to the TUN failed")
}

func (e *Engine) onPanic(component string) {
	e.events.emitError(CodePanic, false, "recovered panic in "+component)
}

func (e *Engine) fatal(code, msg string) {
	if e.stopping.Load() {
		return
	}
	e.log.Error("fatal engine error", "code", code)
	e.events.emitError(code, true, msg)
	e.beginStop()
}

// beginStop starts the teardown once, on its own goroutine.
func (e *Engine) beginStop() {
	e.stopOnce.Do(func() {
		e.stopping.Store(true)
		go e.teardown()
	})
}

func (e *Engine) teardown() {
	ctx, cancel := context.WithTimeout(context.Background(), StopTimeout)
	defer cancel()
	// Aborts every flow and destroys the stack, which detaches the TUN link
	// endpoint and waits for its dispatcher: after this nothing reads the
	// fd, even if some forwarder goroutine is still winding down. Every
	// flow ended here emits flow_close(stop).
	err := e.st.Close(ctx)
	if cerr := e.dev.Close(); cerr != nil && err == nil {
		err = cerr
	}
	// The relay sessions are over: close the DoT connections and wait for
	// their readers.
	if e.dot != nil {
		e.dot.Close()
	}
	// Flows whose goroutine did not finish in time are closed here, so
	// that the app gets a flow_close for every flow_open.
	e.flows.Close(flow.ReasonStop)
	// Delivers every pending event, flow_close(stop) included, before Stop
	// returns. The sink may block: the app keeps consuming during Stop.
	e.events.close()
	e.stopErr = err
	close(e.done)
	e.log.Info("engine stopped")
}

// Stop stops the engine and blocks until every goroutine has exited, at
// most StopTimeout. It is idempotent and safe after a fatal self-stop.
func (e *Engine) Stop() error {
	e.beginStop()
	t := time.NewTimer(StopTimeout + 100*time.Millisecond)
	defer t.Stop()
	select {
	case <-e.done:
		return e.stopErr
	case <-t.C:
		return fmt.Errorf("engine: stop: %w", ErrStopTimeout)
	}
}

// Running reports whether the engine is forwarding (not stopping or
// stopped, including after a fatal error).
func (e *Engine) Running() bool { return !e.stopping.Load() }

// Done is closed when the engine has fully stopped.
func (e *Engine) Done() <-chan struct{} { return e.done }

// NetworkChanged closes every upstream connection so that the apps
// reconnect on the new network.
func (e *Engine) NetworkChanged() {
	if e.stopping.Load() {
		return
	}
	if e.dot != nil {
		// Before the new generation: the queries the relay sends again in
		// it never find a DoT connection opened on the previous network.
		e.dot.Reset()
	}
	e.st.ResetUpstream()
}

// UpdateConfig applies the keys of configJSON accepted while running
// (dnsServers, dnsUpstream, dotServer, dnsFallback, flowUpdateIntervalMs;
// ApplyUpdate). New DNS settings apply to the next query of the fake DNS;
// a change of dnsUpstream or dotServer closes the DoT connections. An
// invalid value leaves the configuration unchanged and returns an error.
// After a stop it is a no-op returning nil.
func (e *Engine) UpdateConfig(configJSON string) error {
	if e.stopping.Load() {
		return nil
	}
	e.cfgMu.Lock()
	defer e.cfgMu.Unlock()
	next, err := e.cfg.ApplyUpdate(configJSON)
	if err != nil {
		return fmt.Errorf("engine: update config: %w", err)
	}
	e.cfg = next
	e.flows.SetUpdateInterval(time.Duration(next.FlowUpdateIntervalMs) * time.Millisecond)
	e.applyDNS(next)
	e.log.Info("config updated", "dnsServers", len(next.DNSServers), "dnsUpstream", next.DNSUpstream,
		"dnsFallback", next.DNSFallback, "flowUpdateIntervalMs", next.FlowUpdateIntervalMs)
	return nil
}

// Config returns a copy of the current configuration.
func (e *Engine) Config() Config {
	e.cfgMu.Lock()
	defer e.cfgMu.Unlock()
	return e.cfg.clone()
}

// Stats returns a snapshot of the counters and of the Go runtime.
func (e *Engine) Stats() Stats {
	c := &e.cnt
	goroutines, heap := readRuntime()
	return Stats{
		UptimeMs:          time.Since(e.started).Milliseconds(),
		TCPActive:         c.TCPActive.Load(),
		UDPActive:         c.UDPActive.Load(),
		TCPOpened:         c.TCPOpened.Load(),
		UDPOpened:         c.UDPOpened.Load(),
		BytesUp:           c.BytesUp.Load(),
		BytesDown:         c.BytesDown.Load(),
		DialErrors:        c.DialErrors.Load(),
		ProtectErrors:     c.ProtectErrors.Load(),
		UDPDropped:        c.UDPDropped.Load(),
		NonUnicastDropped: c.NonUnicastDropped.Load(),
		DialErrorsV4:      c.DialErrorsV4.Load(),
		DialErrorsV6:      c.DialErrorsV6.Load(),
		DialErrorsBy:      dialErrorsBy(c),
		NetworkChanges:    c.NetworkChanges.Load(),
		Goroutines:        goroutines,
		GoHeapBytes:       heap,
		FlowsOpened:       e.flows.Opened(),
		UIDUnknown:        e.flows.UIDUnknown(),
		EventsDropped:     e.events.droppedTotal(),
		DNSQueries:        e.dnsQueries(),
		DNSFailures:       e.dnsFailures(),
		DNSRejected:       c.DNSRejected.Load(),
		ECHPublicNames:    int64(e.names.ECHNamesLen()),
		DNSCacheEntries:   int64(e.names.CacheLen()),
		DNSOverload:       e.dnsOverload(),
		DNSMalformed:      e.names.Malformed(),
		DNSPassive:        e.names.PassiveResponses(),
		UDPFailedDropped:  c.UDPFailedDropped.Load(),
		UDPNegEntries:     int64(e.st.UDPNegEntries()),
		DoTState:          e.dotState(),
		DoTQueries:        e.dotCount((*dns.DoTForwarder).Queries),
		DoTFailures:       e.dotCount((*dns.DoTForwarder).Failures),
		DoTHandshakes:     e.dotCount((*dns.DoTForwarder).Handshakes),
		DNSFallbacks:      e.dnsFallbacks(),
		Geo:               geoLoaded(e.geo),
	}
}

// dotState is off without the fake DNS.
func (e *Engine) dotState() string {
	if e.dot == nil {
		return dns.DoTOff
	}
	return e.dot.State()
}

func (e *Engine) dotCount(f func(*dns.DoTForwarder) int64) int64 {
	if e.dot == nil {
		return 0
	}
	return f(e.dot)
}

func (e *Engine) dnsFallbacks() int64 {
	if e.dnsSel == nil {
		return 0
	}
	return e.dnsSel.Fallbacks()
}

func (e *Engine) dnsQueries() int64 {
	if e.dns == nil {
		return 0
	}
	return e.dns.Queries()
}

func (e *Engine) dnsFailures() int64 {
	if e.dns == nil {
		return 0
	}
	return e.dns.Failures()
}

func (e *Engine) dnsOverload() int64 {
	if e.dns == nil {
		return 0
	}
	return e.dns.Overload()
}
