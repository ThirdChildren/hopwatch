// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"fmt"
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

	TCPDialTimeout     time.Duration
	TCPIdleTimeout     time.Duration
	UDPIdleTimeout     time.Duration
	DNSIdleTimeout     time.Duration
	MaxUDPAssociations int
	MaxInFlightTCP     int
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
	if c.MaxUDPAssociations <= 0 {
		c.MaxUDPAssociations = DefaultMaxUDPAssociations
	}
	if c.MaxInFlightTCP <= 0 {
		c.MaxInFlightTCP = DefaultMaxInFlightTCP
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
	genCancel context.CancelFunc
	tcpFlows  map[*tcpFlow]struct{}
	udpAssocs map[*udpAssoc]struct{}

	sweepKick chan struct{}
	sweepStop chan struct{}

	closeOnce sync.Once
}

// New creates the stack, attaches cfg.Link and starts forwarding.
func New(cfg Config) (*Stack, error) {
	if cfg.Link == nil || cfg.Dialer == nil || cfg.Counters == nil {
		return nil, errors.New("stack: Link, Dialer and Counters are required")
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
		sweepKick: make(chan struct{}, 1),
		sweepStop: make(chan struct{}),
	}
	st.gen, st.genCancel = context.WithCancel(context.Background())

	if err := st.configure(); err != nil {
		st.genCancel()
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
		st.cnt.ProtectErrors.Add(1)
		st.log.Warn("upstream socket protection failed")
		return
	}
	st.cnt.addDialError(dst, err)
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
	st.genCancel()
	st.gen, st.genCancel = context.WithCancel(context.Background())
	flows, assocs := st.snapshotLocked()
	st.mu.Unlock()
	st.cnt.NetworkChanges.Add(1)
	for _, f := range flows {
		f.abort()
	}
	for _, a := range assocs {
		a.close()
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
		st.genCancel()
		flows, assocs := st.snapshotLocked()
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
			f.abort()
		}
		for _, a := range assocs {
			a.close()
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
