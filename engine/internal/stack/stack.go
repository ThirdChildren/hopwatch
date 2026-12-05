// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/netip"
	"sync"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	gstack "gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// Defaults of the forwarding limits and timeouts (docs/plans/M0.md §P5).
const (
	DefaultTCPDialTimeout     = 30 * time.Second
	DefaultTCPIdleTimeout     = 2 * time.Hour
	DefaultUDPIdleTimeout     = 60 * time.Second
	DefaultDNSIdleTimeout     = 10 * time.Second
	DefaultMaxUDPAssociations = 4096
	DefaultMaxInFlightTCP     = 512
	DefaultMaxDNSTCPSessions  = 64
	DefaultUIDTimeout         = 2 * time.Second
)

// Causes of the cancellation of a network generation (Stack.gen), reported
// as the close reason of the flows it ends.
var (
	errStop          = errors.New("stack stopped")
	errNetworkChange = errors.New("network changed")
)

const nicID tcpip.NICID = 1

// Config configures a Stack. Zero durations and limits take the defaults.
type Config struct {
	// Link is the link endpoint carrying the app packets (the TUN). The
	// Stack attaches it and detaches it on Close, but does not own it.
	Link gstack.LinkEndpoint
	// Dialer opens the upstream connections. Required.
	Dialer upstream.Dialer
	// Counters receives the forwarding counters. Required.
	Counters *Counters
	// Logger is used for diagnostics. Nil disables logging.
	Logger *slog.Logger
	// OnPanic is called (from the goroutine that recovered) when a panic is
	// recovered in a single flow; component names the code path. Optional.
	OnPanic func(component string)
	// OnWriteError is called once when writes to the link keep failing,
	// i.e. the TUN is unusable. It must not block. Optional.
	OnWriteError func(tcpip.Error)
	// Flows tracks the flows and emits their events. Nil disables tracking.
	// The stack does not own it: the caller closes it after Close.
	Flows *flow.Tracker
	// OwnerUID resolves the UID of the app owning a flow (proto 6 or 17,
	// src = app side on the TUN, dst = destination), or returns -1. It is
	// called once per flow, never on the packet path (ADR-041): for TCP in
	// parallel with the upstream dial, for UDP before it. Nil: UID -1.
	OwnerUID func(proto int, src, dst netip.AddrPort) int32
	// FakeDNS is the fake DNS address announced to the apps (ADR-039).
	// The zero value turns interception off: DNS is then forwarded like
	// any other traffic.
	FakeDNS netip.Addr
	// DNS answers the queries to FakeDNS on port 53. Required with
	// FakeDNS.
	DNS *dns.Relay
	// Names is the observer of the DNS responses (M1-P5b): its IP->name
	// cache names the flows (dnsName, domain with source dns), it knows
	// the ECH fronts (ADR-075) and it examines the responses of the UDP
	// flows to port 53 of other servers (passive observation, ADR-039
	// point 4). Nil: none of these.
	Names *dns.Observer
	// UIDTimeout bounds the wait for OwnerUID once the TCP dial is done;
	// after it the flow goes on with UID -1 (ADR-064). Default
	// DefaultUIDTimeout.
	UIDTimeout time.Duration

	// monoNow replaces the monotonic clock of the negative entries of
	// the failed UDP dials (tests).
	monoNow func() time.Duration
	// maxUDPNegative bounds those entries (DefaultMaxUDPNegative; tests).
	maxUDPNegative int

	TCPDialTimeout     time.Duration
	TCPIdleTimeout     time.Duration
	UDPIdleTimeout     time.Duration
	DNSIdleTimeout     time.Duration
	MaxUDPAssociations int
	MaxInFlightTCP     int
	// MaxDNSTCPSessions bounds the TCP connections to the fake DNS open at
	// the same time (DefaultMaxDNSTCPSessions); beyond it a SYN gets a RST.
	MaxDNSTCPSessions int
	// SweepInterval is the period of the TCP idle sweeper while there are
	// connections. Default: TCPIdleTimeout / 12.
	SweepInterval time.Duration
}

func (c *Config) setDefaults() {
	def := func(d *time.Duration, v time.Duration) {
		if *d <= 0 {
			*d = v
		}
	}
	def(&c.TCPDialTimeout, DefaultTCPDialTimeout)
	def(&c.TCPIdleTimeout, DefaultTCPIdleTimeout)
	def(&c.UDPIdleTimeout, DefaultUDPIdleTimeout)
	def(&c.DNSIdleTimeout, DefaultDNSIdleTimeout)
	def(&c.SweepInterval, c.TCPIdleTimeout/12)
	def(&c.UIDTimeout, DefaultUIDTimeout)
	if c.MaxUDPAssociations <= 0 {
		c.MaxUDPAssociations = DefaultMaxUDPAssociations
	}
	if c.MaxInFlightTCP <= 0 {
		c.MaxInFlightTCP = DefaultMaxInFlightTCP
	}
	if c.MaxDNSTCPSessions <= 0 {
		c.MaxDNSTCPSessions = DefaultMaxDNSTCPSessions
	}
	if c.Logger == nil {
		c.Logger = slog.New(slog.DiscardHandler)
	}
}

// Stack is a running gVisor stack with its forwarders.
type Stack struct {
	cfg   Config
	s     *gstack.Stack
	link  *filterLink
	log   *slog.Logger
	cnt   *Counters
	epoch time.Time

	// wg tracks every goroutine started by the forwarders.
	wg sync.WaitGroup

	mu      sync.Mutex
	closing bool
	// gen is cancelled on network change and on Close: it bounds every
	// upstream dial.
	gen       context.Context
	genCancel context.CancelCauseFunc
	// life is cancelled on Close only (fake DNS sessions).
	life       context.Context
	lifeCancel context.CancelFunc
	tcpFlows   map[*tcpFlow]struct{}
	udpAssocs  map[*udpAssoc]struct{}
	// dnsConns are the app sides of the fake DNS sessions (dns.go), with
	// true for TCP; dnsUDP and dnsTCP count them by transport (the UDP
	// ones count against MaxUDPAssociations, the TCP ones against
	// MaxDNSTCPSessions).
	dnsConns       map[io.Closer]bool
	dnsUDP, dnsTCP int
	// udpNeg holds the 5-tuples whose UDP dial failed (udpneg.go).
	udpNeg *udpNegTable

	sweepKick chan struct{}
	sweepStop chan struct{}

	closeOnce sync.Once
}

// New creates the stack, attaches cfg.Link and starts forwarding.
func New(cfg Config) (*Stack, error) {
	if cfg.Link == nil || cfg.Dialer == nil || cfg.Counters == nil {
		return nil, errors.New("stack: Link, Dialer and Counters are required")
	}
	if cfg.FakeDNS.IsValid() && cfg.DNS == nil {
		return nil, errors.New("stack: FakeDNS requires DNS")
	}
	cfg.setDefaults()

	s := gstack.New(gstack.Options{
		NetworkProtocols:   []gstack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []gstack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol4, icmp.NewProtocol6},
	})
	st := &Stack{
		cfg:       cfg,
		s:         s,
		log:       cfg.Logger,
		cnt:       cfg.Counters,
		epoch:     time.Now(),
		tcpFlows:  make(map[*tcpFlow]struct{}),
		udpAssocs: make(map[*udpAssoc]struct{}),
		dnsConns:  make(map[io.Closer]bool),
		udpNeg:    newUDPNegTable(cfg.maxUDPNegative),
		sweepKick: make(chan struct{}, 1),
		sweepStop: make(chan struct{}),
	}
	st.gen, st.genCancel = context.WithCancelCause(context.Background())
	st.life, st.lifeCancel = context.WithCancel(context.Background())

	if err := st.configure(); err != nil {
		st.lifeCancel()
		st.genCancel(errStop)
		if st.link != nil {
			st.link.detach()
		}
		s.Destroy()
		return nil, err
	}
	st.wg.Add(1)
	go st.sweepTCP()
	return st, nil
}

func (st *Stack) configure() error {
	s := st.s
	for _, opt := range []tcpip.SettableTransportProtocolOption{
		new(tcpip.TCPSACKEnabled(true)),
		new(tcpip.TCPModerateReceiveBufferOption(true)),
	} {
		if err := s.SetTransportProtocolOption(tcp.ProtocolNumber, opt); err != nil {
			return fmt.Errorf("stack: tcp option: %s", err)
		}
	}

	// ICMP is not forwarded in M0. The default handlers consume every ICMP
	// packet that no endpoint claims, which also stops the network layer
	// from answering echo requests for remote hosts (fake ~0 ms pings).
	drop := func(gstack.TransportEndpointID, *gstack.PacketBuffer) bool { return true }
	s.SetTransportProtocolHandler(header.ICMPv4ProtocolNumber, drop)
	s.SetTransportProtocolHandler(header.ICMPv6ProtocolNumber, drop)

	tcpFwd := tcp.NewForwarder(s, 0, st.cfg.MaxInFlightTCP, st.handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)
	udpFwd := udp.NewForwarder(s, st.handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	link := newFilterLink(st.cfg.Link, st.cnt, st.cfg.OnWriteError)
	if err := s.CreateNICWithOptions(nicID, link, gstack.NICOptions{Name: "tun"}); err != nil {
		return fmt.Errorf("stack: create nic: %s", err)
	}
	st.link = link
	if err := s.SetPromiscuousMode(nicID, true); err != nil {
		return fmt.Errorf("stack: promiscuous mode: %s", err)
	}
	if err := s.SetSpoofing(nicID, true); err != nil {
		return fmt.Errorf("stack: spoofing: %s", err)
	}
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: nicID},
		{Destination: header.IPv6EmptySubnet, NIC: nicID},
	})
	return nil
}

// enter registers a forwarder goroutine. It returns the current network
// generation context, or false if the stack is closing.
func (st *Stack) enter() (context.Context, bool) {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing {
		return nil, false
	}
	st.wg.Add(1)
	return st.gen, true
}

// now returns a monotonic timestamp used for idle tracking.
func (st *Stack) now() int64 { return int64(time.Since(st.epoch)) }

// recoverFlow must be deferred at the top of every forwarder goroutine: a
// panic closes only the flow that caused it (cleanup, if not nil, aborts
// it) and is reported as a non-fatal engine error.
func (st *Stack) recoverFlow(component string, cleanup func()) {
	if r := recover(); r != nil {
		if cleanup != nil {
			cleanup()
		}
		// The panic value may contain addresses: debug level only.
		st.log.Error("recovered panic in flow", "component", component)
		st.log.Debug("panic value", "component", component, "value", fmt.Sprint(r))
		if st.cfg.OnPanic != nil {
			st.cfg.OnPanic(component)
		}
	}
}

// countDialError counts a failed upstream dial towards dst: protection
// failures in ProtectErrors, everything else in DialErrors by family and
// class.
func (st *Stack) countDialError(dst netip.AddrPort, err error) {
	if errors.Is(err, upstream.ErrProtect) {
		st.log.Warn("upstream socket protection failed")
	}
	st.cnt.CountDialError(dst, err)
}

// genReason is the close reason of a flow ended by the cancellation of its
// network generation: network_change after ResetUpstream, stop otherwise.
func genReason(gen context.Context) flow.Reason {
	if errors.Is(context.Cause(gen), errNetworkChange) {
		return flow.ReasonNetworkChange
	}
	return flow.ReasonStop
}

// reportDialFailure reports a flow whose upstream dial failed: flow_open
// and flow_close with dial_failed and the error class ("protect" for a
// protection failure), or with the reason of the cancellation if the dial
// was cancelled by a network change or a stop (ADR-063).
func (st *Stack) reportDialFailure(gen context.Context, o flow.Open, err error) {
	switch {
	case gen.Err() != nil:
		st.cfg.Flows.Failed(o, genReason(gen), "")
	case errors.Is(err, upstream.ErrProtect):
		st.cfg.Flows.Failed(o, flow.ReasonDialFailed, "protect")
	default:
		st.cfg.Flows.Failed(o, flow.ReasonDialFailed, classifyDialError(err).String())
	}
}

// uidLookup is a pending OwnerUID call.
type uidLookup struct {
	ch      chan int32
	timeout time.Duration
}

// lookupUID starts resolving the owner of o on its own goroutine, so that
// the binder call runs in parallel with the upstream dial (ADR-041).
func (st *Stack) lookupUID(o flow.Open) uidLookup {
	if st.cfg.OwnerUID == nil {
		return uidLookup{}
	}
	l := uidLookup{ch: make(chan int32, 1), timeout: st.cfg.UIDTimeout}
	st.wg.Add(1) // the caller holds a wg slot: the counter is not zero
	go func() {
		defer st.wg.Done()
		l.ch <- st.ownerUID(o)
	}()
	return l
}

// wait returns the UID, or -1 if there is no resolver or it did not
// answer within the timeout.
func (l uidLookup) wait() int32 {
	if l.ch == nil {
		return flow.UnknownUID
	}
	select {
	case uid := <-l.ch:
		return uid
	default:
	}
	t := time.NewTimer(l.timeout)
	defer t.Stop()
	select {
	case uid := <-l.ch:
		return uid
	case <-t.C:
		return flow.UnknownUID
	}
}

// ownerUID calls the OwnerUID callback, turning a panic into UID -1.
func (st *Stack) ownerUID(o flow.Open) (uid int32) {
	if st.cfg.OwnerUID == nil {
		return flow.UnknownUID
	}
	uid = flow.UnknownUID
	defer st.recoverFlow("uid", nil)
	return st.cfg.OwnerUID(int(o.Proto), o.Src, o.Dst)
}

// ResetUpstream closes every forwarded connection: TCP apps get a RST, UDP
// associations are dropped and dials in progress are cancelled. Called when
// the underlying network changes, so that apps reconnect on the new one.
func (st *Stack) ResetUpstream() {
	st.mu.Lock()
	if st.closing {
		st.mu.Unlock()
		return
	}
	st.genCancel(errNetworkChange)
	st.gen, st.genCancel = context.WithCancelCause(context.Background())
	// A new network (or a permission just granted) is tried at once.
	st.udpNeg.clear()
	flows, assocs := st.snapshotLocked()
	st.mu.Unlock()
	st.cnt.NetworkChanges.Add(1)
	for _, f := range flows {
		f.abort(flow.ReasonNetworkChange)
	}
	for _, a := range assocs {
		a.close(flow.ReasonNetworkChange)
	}
	st.log.Info("upstream reset", "tcp", len(flows), "udp", len(assocs))
}

func (st *Stack) snapshotLocked() ([]*tcpFlow, []*udpAssoc) {
	flows := make([]*tcpFlow, 0, len(st.tcpFlows))
	for f := range st.tcpFlows {
		flows = append(flows, f)
	}
	assocs := make([]*udpAssoc, 0, len(st.udpAssocs))
	for a := range st.udpAssocs {
		assocs = append(assocs, a)
	}
	return flows, assocs
}

// Close detaches the link endpoint (stopping its dispatcher), aborts every
// flow, destroys the gVisor stack and waits for the forwarder
// goroutines until ctx is done. It is idempotent; later calls only wait.
func (st *Stack) Close(ctx context.Context) error {
	st.closeOnce.Do(func() {
		st.mu.Lock()
		st.closing = true
		// life first: a fake DNS query that sees its generation cancelled
		// by the stop must also see the stop (dns.Relay.exchange).
		st.lifeCancel()
		st.genCancel(errStop)
		flows, assocs := st.snapshotLocked()
		dnsConns := make([]io.Closer, 0, len(st.dnsConns))
		for c := range st.dnsConns {
			dnsConns = append(dnsConns, c)
		}
		st.mu.Unlock()
		close(st.sweepStop)
		// Stop the inbound dispatcher first, while no gVisor lock is held.
		// gStack.Destroy would otherwise detach the link from inside
		// Stack.Wait with the stack mutex held, and wait for a dispatcher
		// that may be delivering a packet inline and need that same mutex
		// for a read lock (e.g. a RST for a segment of a just-aborted flow:
		// replyWithReset -> FindRoute/FindNICNameFromID). That deadlock hung
		// Stop forever under load (ADR-027, point 9).
		st.link.detach()
		for _, f := range flows {
			f.abort(flow.ReasonStop)
		}
		for _, a := range assocs {
			a.close(flow.ReasonStop)
		}
		for _, c := range dnsConns {
			_ = c.Close()
		}
		st.s.Destroy()
	})
	done := make(chan struct{})
	go func() {
		st.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
		return nil
	case <-ctx.Done():
		return fmt.Errorf("stack: close: %w", ctx.Err())
	}
}
