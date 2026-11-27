// SPDX-License-Identifier: GPL-3.0-or-later

// Package netpair builds in-memory test networks: an "app" gVisor stack
// (standing in for the Android apps behind the TUN) linked to the engine,
// loopback echo servers and a dialer that redirects test destinations to
// them. Test-only: never import it from production code.
package netpair

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"

	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// Addresses of the app side of the TUN (same as HopVpnService).
var (
	AppV4 = netip.MustParseAddr("10.111.222.1")
	AppV6 = netip.MustParseAddr("fd00:6877::1")
)

const appNIC tcpip.NICID = 1

// App is the gVisor stack of the simulated apps.
type App struct {
	S *stack.Stack
}

// NewApp creates the app stack on link, with the TUN addresses and default
// routes for IPv4 and IPv6.
func NewApp(link stack.LinkEndpoint) (*App, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol4, icmp.NewProtocol6},
	})
	if err := s.CreateNIC(appNIC, link); err != nil {
		s.Destroy()
		return nil, fmt.Errorf("create nic: %s", err)
	}
	for _, a := range []netip.Addr{AppV4, AppV6} {
		pa := tcpip.ProtocolAddress{Protocol: protoOf(a), AddressWithPrefix: toTCPIP(a).WithPrefix()}
		if err := s.AddProtocolAddress(appNIC, pa, stack.AddressProperties{}); err != nil {
			s.Destroy()
			return nil, fmt.Errorf("add address: %s", err)
		}
	}
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: appNIC},
		{Destination: header.IPv6EmptySubnet, NIC: appNIC},
	})
	return &App{S: s}, nil
}

// Close destroys the app stack.
func (a *App) Close() { a.S.Destroy() }

// DialTCP connects from the app stack to dst (through the engine).
func (a *App) DialTCP(ctx context.Context, dst netip.AddrPort) (*gonet.TCPConn, error) {
	return gonet.DialContextTCP(ctx, a.S, fullAddr(dst), protoOf(dst.Addr()))
}

// DialUDP opens a connected UDP socket on the app stack towards dst.
func (a *App) DialUDP(dst netip.AddrPort) (*gonet.UDPConn, error) {
	fa := fullAddr(dst)
	return gonet.DialUDP(a.S, nil, &fa, protoOf(dst.Addr()))
}

func fullAddr(ap netip.AddrPort) tcpip.FullAddress {
	return tcpip.FullAddress{NIC: appNIC, Addr: toTCPIP(ap.Addr()), Port: ap.Port()}
}

func toTCPIP(a netip.Addr) tcpip.Address {
	if a.Is4() {
		return tcpip.AddrFrom4(a.As4())
	}
	return tcpip.AddrFrom16(a.As16())
}

func protoOf(a netip.Addr) tcpip.NetworkProtocolNumber {
	if a.Is4() {
		return ipv4.ProtocolNumber
	}
	return ipv6.ProtocolNumber
}

// Wire moves packets between two channel endpoints in both directions
// until stop is called. stop waits for the copying goroutines.
func Wire(a, b *channel.Endpoint) (stop func()) {
	ctx, cancel := context.WithCancel(context.Background())
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); Shuttle(ctx, a, b.InjectInbound) }()
	go func() { defer wg.Done(); Shuttle(ctx, b, a.InjectInbound) }()
	return func() { cancel(); wg.Wait() }
}

// Shuttle reads outbound packets from ep and hands a fresh copy to inject
// until ctx is done.
func Shuttle(ctx context.Context, ep *channel.Endpoint, inject func(tcpip.NetworkProtocolNumber, *stack.PacketBuffer)) {
	for {
		pkt := ep.ReadContext(ctx)
		if pkt == nil {
			return
		}
		proto := pkt.NetworkProtocolNumber
		cp := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: pkt.ToBuffer()})
		pkt.DecRef()
		inject(proto, cp)
		cp.DecRef()
	}
}

// RedirectDialer sends every dial to Map(dst) through Inner, so tests can
// target "remote" addresses that are served on loopback while still using
// the real dialing code (and its Protect call).
type RedirectDialer struct {
	Inner upstream.Dialer
	Map   func(netip.AddrPort) netip.AddrPort
}

// DialTCP implements upstream.Dialer.
func (d RedirectDialer) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.Inner.DialTCP(ctx, d.Map(dst))
}

// DialUDP implements upstream.Dialer.
func (d RedirectDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.Inner.DialUDP(ctx, d.Map(dst))
}

// ToLoopbackPort maps every destination to 127.0.0.1 on the same port.
func ToLoopbackPort(dst netip.AddrPort) netip.AddrPort {
	return netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), dst.Port())
}

// EchoTCP is a loopback TCP server echoing every byte. When the client
// half-closes, it finishes echoing and half-closes too.
type EchoTCP struct {
	ln *net.TCPListener
	wg sync.WaitGroup

	mu    sync.Mutex
	conns map[net.Conn]struct{}
}

// NewEchoTCP starts the server on 127.0.0.1 and a random port.
func NewEchoTCP() (*EchoTCP, error) {
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return nil, err
	}
	e := &EchoTCP{ln: ln, conns: map[net.Conn]struct{}{}}
	e.wg.Add(1)
	go e.serve()
	return e, nil
}

// Port returns the listening port.
func (e *EchoTCP) Port() uint16 { return e.ln.Addr().(*net.TCPAddr).AddrPort().Port() }

func (e *EchoTCP) serve() {
	defer e.wg.Done()
	for {
		c, err := e.ln.AcceptTCP()
		if err != nil {
			return
		}
		e.mu.Lock()
		e.conns[c] = struct{}{}
		e.mu.Unlock()
		e.wg.Add(1)
		go func() {
			defer e.wg.Done()
			_, _ = io.Copy(c, c)
			_ = c.CloseWrite()
			// Wait for the peer to close, then release.
			_, _ = io.Copy(io.Discard, c)
			_ = c.Close()
			e.mu.Lock()
			delete(e.conns, c)
			e.mu.Unlock()
		}()
	}
}

// Close stops the server and closes its connections.
func (e *EchoTCP) Close() {
	_ = e.ln.Close()
	e.mu.Lock()
	for c := range e.conns {
		_ = c.Close()
	}
	e.mu.Unlock()
	e.wg.Wait()
}

// EchoUDP is a loopback UDP server echoing every datagram.
type EchoUDP struct {
	c  *net.UDPConn
	wg sync.WaitGroup
}

// NewEchoUDP starts the server on 127.0.0.1 and a random port.
func NewEchoUDP() (*EchoUDP, error) {
	c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return nil, err
	}
	e := &EchoUDP{c: c}
	e.wg.Add(1)
	go func() {
		defer e.wg.Done()
		buf := make([]byte, 65535)
		for {
			n, addr, err := c.ReadFromUDPAddrPort(buf)
			if err != nil {
				if errors.Is(err, net.ErrClosed) {
					return
				}
				continue
			}
			_, _ = c.WriteToUDPAddrPort(buf[:n], addr)
		}
	}()
	return e, nil
}

// Port returns the listening port.
func (e *EchoUDP) Port() uint16 { return e.c.LocalAddr().(*net.UDPAddr).AddrPort().Port() }

// Close stops the server.
func (e *EchoUDP) Close() {
	_ = e.c.Close()
	e.wg.Wait()
}
