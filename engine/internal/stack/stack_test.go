// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"io"
	"math/rand/v2"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	gstack "gvisor.dev/gvisor/pkg/tcpip/stack"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

// Remote test destinations (TEST-NET-2 and the IPv6 documentation prefix).
// The redirecting dialer serves them on 127.0.0.1, same port.
var (
	remoteV4 = netip.MustParseAddr("198.51.100.10")
	remoteV6 = netip.MustParseAddr("2001:db8::10")
)

const linkQueue = 4096

// env is an engine stack wired to an app stack through two channel
// endpoints.
type env struct {
	t       testing.TB
	engLink *channel.Endpoint
	appLink *channel.Endpoint
	st      *Stack
	app     *netpair.App
	cnt     *Counters
	unwire  func()
	closed  bool
}

func allowAll(int) bool { return true }

func loopbackDialer(protect upstream.ProtectFunc) upstream.Dialer {
	return netpair.RedirectDialer{Inner: upstream.NewDirect(protect), Map: netpair.ToLoopbackPort}
}

func newEnv(t testing.TB, cfg Config) *env {
	t.Helper()
	e := &env{t: t, cnt: &Counters{}}
	e.engLink = channel.New(linkQueue, 1500, "")
	e.appLink = channel.New(linkQueue, 1500, "")
	if cfg.Dialer == nil {
		cfg.Dialer = loopbackDialer(allowAll)
	}
	cfg.Link = e.engLink
	cfg.Counters = e.cnt
	st, err := New(cfg)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	e.st = st
	app, err := netpair.NewApp(e.appLink)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	e.app = app
	e.unwire = netpair.Wire(e.engLink, e.appLink)
	t.Cleanup(e.close)
	return e
}

func (e *env) close() {
	if e.closed {
		return
	}
	e.closed = true
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := e.st.Close(ctx); err != nil {
		e.t.Errorf("Stack.Close: %v", err)
	}
	e.unwire()
	e.app.Close()
}

func (e *env) dialTCP(dst netip.AddrPort) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return e.app.DialTCP(ctx, dst)
}

func waitFor(t testing.TB, what string, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func echoTCP(t testing.TB) *netpair.EchoTCP {
	t.Helper()
	s, err := netpair.NewEchoTCP()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

func echoUDP(t testing.TB) *netpair.EchoUDP {
	t.Helper()
	s, err := netpair.NewEchoUDP()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

// closedPort returns a loopback TCP port with nothing listening.
func closedPort(t testing.TB) uint16 {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := ln.Addr().(*net.TCPAddr).AddrPort().Port()
	_ = ln.Close()
	return p
}

func TestTCPEcho10MB(t *testing.T) {
	const size = 10 << 20
	for _, remote := range []netip.Addr{remoteV4, remoteV6} {
		t.Run(remote.String(), func(t *testing.T) {
			srv := echoTCP(t)
			e := newEnv(t, Config{})
			c, err := e.dialTCP(netip.AddrPortFrom(remote, srv.Port()))
			if err != nil {
				t.Fatalf("dial: %v", err)
			}
			defer func() { _ = c.Close() }()

			sent := sha256.New()
			var werr error
			var wg sync.WaitGroup
			wg.Add(1)
			go func() {
				defer wg.Done()
				rng := rand.New(rand.NewPCG(1, 2))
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
			n, err := io.Copy(recv, c) // until the echoed FIN
			wg.Wait()
			if werr != nil {
				t.Fatalf("write: %v", werr)
			}
			if err != nil || n != size {
				t.Fatalf("read %d bytes, err %v; want %d", n, err, size)
			}
			if !bytes.Equal(sent.Sum(nil), recv.Sum(nil)) {
				t.Fatal("echoed data checksum mismatch")
			}
			if up, down := e.cnt.BytesUp.Load(), e.cnt.BytesDown.Load(); up != size || down != size {
				t.Errorf("BytesUp/Down = %d/%d, want %d", up, down, size)
			}
			if got := e.cnt.TCPOpened.Load(); got != 1 {
				t.Errorf("TCPOpened = %d, want 1", got)
			}
		})
	}
}

// TestTCPHalfClose: the app's FIN reaches the server, and the server's FIN
// (sent after it has echoed everything) reaches the app, data intact.
func TestTCPHalfClose(t *testing.T) {
	srv := echoTCP(t)
	e := newEnv(t, Config{})
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write([]byte("half-close")); err != nil {
		t.Fatal(err)
	}
	if err := c.(interface{ CloseWrite() error }).CloseWrite(); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	got, err := io.ReadAll(c)
	if err != nil || string(got) != "half-close" {
		t.Fatalf("ReadAll = (%q, %v), want (\"half-close\", nil)", got, err)
	}
	waitFor(t, "flow closed", 2*time.Second, func() bool { return e.cnt.TCPActive.Load() == 0 })
}

func TestTCP500Concurrent(t *testing.T) {
	const conns = 500
	srv := echoTCP(t)
	e := newEnv(t, Config{})
	dst := netip.AddrPortFrom(remoteV4, srv.Port())
	var wg sync.WaitGroup
	var failed atomic.Int32
	var firstErr atomic.Value
	for i := range conns {
		wg.Add(1)
		go func() {
			defer wg.Done()
			err := func() error {
				c, err := e.dialTCP(dst)
				if err != nil {
					return err
				}
				defer func() { _ = c.Close() }()
				msg := bytes.Repeat([]byte{byte(i)}, 4096)
				if _, err := c.Write(msg); err != nil {
					return err
				}
				_ = c.SetReadDeadline(time.Now().Add(20 * time.Second))
				got := make([]byte, len(msg))
				if _, err := io.ReadFull(c, got); err != nil {
					return err
				}
				if !bytes.Equal(got, msg) {
					return errors.New("payload mismatch")
				}
				return nil
			}()
			if err != nil {
				failed.Add(1)
				firstErr.CompareAndSwap(nil, err)
			}
		}()
	}
	wg.Wait()
	if n := failed.Load(); n > 0 {
		t.Fatalf("%d/%d connections failed, first: %v", n, conns, firstErr.Load())
	}
	if got := e.cnt.TCPOpened.Load(); got != conns {
		t.Errorf("TCPOpened = %d, want %d", got, conns)
	}
	waitFor(t, "all flows closed", 10*time.Second, func() bool { return e.cnt.TCPActive.Load() == 0 })
}

// TestTCPClosedPortRST is ADR-012: a refused upstream becomes an immediate
// RST to the app, not a connection that succeeds and then dies.
func TestTCPClosedPortRST(t *testing.T) {
	e := newEnv(t, Config{})
	port := closedPort(t)
	start := time.Now()
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, port))
	elapsed := time.Since(start)
	if err == nil {
		_ = c.Close()
		t.Fatal("dial to a closed port succeeded")
	}
	if elapsed > 100*time.Millisecond {
		t.Errorf("RST after %v, want < 100ms", elapsed)
	}
	if got := e.cnt.DialErrors.Load(); got != 1 {
		t.Errorf("DialErrors = %d, want 1", got)
	}
	if got := e.cnt.TCPOpened.Load(); got != 0 {
		t.Errorf("TCPOpened = %d, want 0", got)
	}
}

type failDialer struct{ err error }

func (d failDialer) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) { return nil, d.err }
func (d failDialer) DialUDP(context.Context, netip.AddrPort) (net.Conn, error) { return nil, d.err }

func TestTCPUnreachableRST(t *testing.T) {
	e := newEnv(t, Config{Dialer: failDialer{err: syscall.ENETUNREACH}})
	start := time.Now()
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV6, 443))
	if err == nil {
		_ = c.Close()
		t.Fatal("dial succeeded")
	}
	if elapsed := time.Since(start); elapsed > 100*time.Millisecond {
		t.Errorf("RST after %v, want < 100ms", elapsed)
	}
}

// TestProtectFalseAbortsFlow: with Protect refusing, no connect() is issued
// (getpeername is ENOTCONN inside Protect and the server sees nothing), the
// app gets a RST and protectErrors counts it.
func TestProtectFalseAbortsFlow(t *testing.T) {
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	var calls, unconnected atomic.Int32
	protect := func(fd int) bool {
		calls.Add(1)
		if _, err := unix.Getpeername(fd); errors.Is(err, unix.ENOTCONN) {
			unconnected.Add(1)
		}
		return false
	}
	e := newEnv(t, Config{Dialer: loopbackDialer(protect)})
	port := ln.Addr().(*net.TCPAddr).AddrPort().Port()

	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, port))
	if err == nil {
		_ = c.Close()
		t.Fatal("dial succeeded although Protect returned false")
	}
	if calls.Load() != 1 || unconnected.Load() != 1 {
		t.Errorf("Protect calls %d (unconnected %d), want 1 (1)", calls.Load(), unconnected.Load())
	}
	if got := e.cnt.ProtectErrors.Load(); got != 1 {
		t.Errorf("ProtectErrors = %d, want 1", got)
	}
	if got := e.cnt.DialErrors.Load(); got != 0 {
		t.Errorf("DialErrors = %d, want 0 (protect failures are counted apart)", got)
	}
	_ = ln.SetDeadline(time.Now().Add(150 * time.Millisecond))
	if sc, err := ln.Accept(); err == nil {
		_ = sc.Close()
		t.Fatal("the server received a connection: connect() was issued")
	}

	// UDP: the association is dropped, nothing is sent.
	uc, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, 9))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = uc.Close() }()
	if _, err := uc.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "udp protect error", 2*time.Second, func() bool { return e.cnt.ProtectErrors.Load() == 2 })
	if got := e.cnt.UDPOpened.Load(); got != 0 {
		t.Errorf("UDPOpened = %d, want 0", got)
	}
}

func udpRoundTrip(t *testing.T, c net.Conn, msg []byte) {
	t.Helper()
	if _, err := c.Write(msg); err != nil {
		t.Fatalf("write: %v", err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 2048)
	n, err := c.Read(buf)
	if err != nil || !bytes.Equal(buf[:n], msg) {
		t.Fatalf("read (%q, %v), want %q", buf[:n], err, msg)
	}
}

func TestUDPEcho(t *testing.T) {
	for _, remote := range []netip.Addr{remoteV4, remoteV6} {
		t.Run(remote.String(), func(t *testing.T) {
			srv := echoUDP(t)
			e := newEnv(t, Config{})
			c, err := e.app.DialUDP(netip.AddrPortFrom(remote, srv.Port()))
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = c.Close() }()
			for i := range 20 {
				udpRoundTrip(t, c, bytes.Repeat([]byte{byte(i)}, 100+i*50))
			}
			if got := e.cnt.UDPOpened.Load(); got != 1 {
				t.Errorf("UDPOpened = %d, want 1 (one association per 5-tuple)", got)
			}
			if got := e.cnt.UDPActive.Load(); got != 1 {
				t.Errorf("UDPActive = %d, want 1", got)
			}
		})
	}
}

func TestUDPIdleExpiry(t *testing.T) {
	srv := echoUDP(t)
	// Port 53 gets the DNS timeout; the redirect sends it to the echo server.
	dialer := netpair.RedirectDialer{Inner: upstream.NewDirect(allowAll), Map: func(netip.AddrPort) netip.AddrPort {
		return netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), srv.Port())
	}}
	e := newEnv(t, Config{Dialer: dialer, UDPIdleTimeout: 300 * time.Millisecond, DNSIdleTimeout: 50 * time.Millisecond})

	dns, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = dns.Close() }()
	other, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, 4433))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = other.Close() }()
	udpRoundTrip(t, dns, []byte("query"))
	udpRoundTrip(t, other, []byte("quic"))
	if got := e.cnt.UDPActive.Load(); got != 2 {
		t.Fatalf("UDPActive = %d, want 2", got)
	}
	// Traffic keeps the long-timeout association alive past its timeout.
	for range 4 {
		time.Sleep(100 * time.Millisecond)
		udpRoundTrip(t, other, []byte("keep"))
	}
	if got := e.cnt.UDPActive.Load(); got != 1 {
		t.Errorf("UDPActive = %d after 400ms, want 1 (DNS expired, active one alive)", got)
	}
	waitFor(t, "idle association expired", 2*time.Second, func() bool { return e.cnt.UDPActive.Load() == 0 })
	// A new datagram opens a new association.
	udpRoundTrip(t, other, []byte("again"))
	if got := e.cnt.UDPOpened.Load(); got != 3 {
		t.Errorf("UDPOpened = %d, want 3", got)
	}
}

func TestUDPAssociationLimit(t *testing.T) {
	if DefaultMaxUDPAssociations != 4096 {
		t.Fatalf("DefaultMaxUDPAssociations = %d, want 4096 (ADR-019)", DefaultMaxUDPAssociations)
	}
	// A small limit keeps the test under the race detector's goroutine cap;
	// the code path is the same as with the default.
	const limit = 16
	srv := echoUDP(t)
	e := newEnv(t, Config{MaxUDPAssociations: limit})
	var conns []net.Conn
	defer func() {
		for _, c := range conns {
			_ = c.Close()
		}
	}()
	for range limit {
		c, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		conns = append(conns, c)
		udpRoundTrip(t, c, []byte("in"))
	}
	extra, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	conns = append(conns, extra)
	if _, err := extra.Write([]byte("over")); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "udpDropped", 2*time.Second, func() bool { return e.cnt.UDPDropped.Load() == 1 })
	_ = extra.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	if n, err := extra.Read(make([]byte, 16)); err == nil {
		t.Fatalf("over-limit association got a %d-byte reply", n)
	}
	if got := e.cnt.UDPActive.Load(); got != limit {
		t.Errorf("UDPActive = %d, want %d", got, limit)
	}
}

// rawEnv is an engine stack whose link is driven directly by the test.
func rawEnv(t *testing.T) (*Stack, *channel.Endpoint, *Counters) {
	t.Helper()
	link := channel.New(64, 1500, "")
	cnt := &Counters{}
	st, err := New(Config{Link: link, Dialer: failDialer{err: syscall.ENETUNREACH}, Counters: cnt})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := st.Close(context.Background()); err != nil {
			t.Error(err)
		}
	})
	return st, link, cnt
}

func inject(link *channel.Endpoint, proto tcpip.NetworkProtocolNumber, b []byte) {
	pkt := gstack.NewPacketBuffer(gstack.PacketBufferOptions{Payload: buffer.MakeWithData(b)})
	link.InjectInbound(proto, pkt)
	pkt.DecRef()
}

func assertNoOutput(t *testing.T, link *channel.Endpoint) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	if pkt := link.ReadContext(ctx); pkt != nil {
		pkt.DecRef()
		t.Fatal("the stack sent a packet, want none")
	}
}

func ipv4Packet(dst netip.Addr, proto tcpip.TransportProtocolNumber, l4 []byte) []byte {
	b := make([]byte, header.IPv4MinimumSize+len(l4))
	ip := header.IPv4(b)
	ip.Encode(&header.IPv4Fields{
		TotalLength: uint16(len(b)), TTL: 64, Protocol: uint8(proto),
		SrcAddr: tcpip.AddrFrom4(netpair.AppV4.As4()), DstAddr: tcpip.AddrFrom4(dst.As4()),
	})
	ip.SetChecksum(^ip.CalculateChecksum())
	copy(b[header.IPv4MinimumSize:], l4)
	return b
}

func ipv6Packet(dst netip.Addr, proto tcpip.TransportProtocolNumber, l4 []byte) []byte {
	b := make([]byte, header.IPv6MinimumSize+len(l4))
	header.IPv6(b).Encode(&header.IPv6Fields{
		PayloadLength: uint16(len(l4)), TransportProtocol: proto, HopLimit: 64,
		SrcAddr: tcpip.AddrFrom16(netpair.AppV6.As16()), DstAddr: tcpip.AddrFrom16(dst.As16()),
	})
	copy(b[header.IPv6MinimumSize:], l4)
	return b
}

func icmpv4Echo() []byte {
	b := make([]byte, header.ICMPv4MinimumSize+8)
	h := header.ICMPv4(b)
	h.SetType(header.ICMPv4Echo)
	h.SetIdent(7)
	h.SetSequence(1)
	copy(b[header.ICMPv4MinimumSize:], "pingpong")
	h.SetChecksum(^checksum.Checksum(b, 0))
	return b
}

func icmpv6Echo(dst netip.Addr) []byte {
	b := make([]byte, header.ICMPv6EchoMinimumSize+8)
	h := header.ICMPv6(b)
	h.SetType(header.ICMPv6EchoRequest)
	h.SetIdent(7)
	h.SetSequence(1)
	copy(b[header.ICMPv6EchoMinimumSize:], "pingpong")
	h.SetChecksum(header.ICMPv6Checksum(header.ICMPv6ChecksumParams{
		Header: h, Src: tcpip.AddrFrom16(netpair.AppV6.As16()), Dst: tcpip.AddrFrom16(dst.As16()),
	}))
	return b
}

func udpDatagram(src, dst netip.Addr, dport uint16, payload []byte) []byte {
	b := make([]byte, header.UDPMinimumSize+len(payload))
	u := header.UDP(b)
	u.Encode(&header.UDPFields{SrcPort: 40000, DstPort: dport, Length: uint16(len(b))})
	copy(b[header.UDPMinimumSize:], payload)
	var s, d tcpip.Address
	if dst.Is4() {
		s, d = tcpip.AddrFrom4(src.As4()), tcpip.AddrFrom4(dst.As4())
	} else {
		s, d = tcpip.AddrFrom16(src.As16()), tcpip.AddrFrom16(dst.As16())
	}
	xsum := header.PseudoHeaderChecksum(header.UDPProtocolNumber, s, d, uint16(len(b)))
	u.SetChecksum(^checksum.Checksum(b, xsum))
	return b
}

// TestNoICMPEchoReply: ICMP is not forwarded, and the stack must not answer
// pings to remote hosts itself (a fake ~0 ms reply would be a lie).
func TestNoICMPEchoReply(t *testing.T) {
	st, link, _ := rawEnv(t)
	inject(link, ipv4.ProtocolNumber, ipv4Packet(remoteV4, header.ICMPv4ProtocolNumber, icmpv4Echo()))
	inject(link, ipv6.ProtocolNumber, ipv6Packet(remoteV6, header.ICMPv6ProtocolNumber, icmpv6Echo(remoteV6)))
	assertNoOutput(t, link)
	icmp := st.s.Stats().ICMP
	if got := icmp.V4.PacketsReceived.EchoRequest.Value(); got != 1 {
		t.Errorf("ICMPv4 echo requests received = %d, want 1 (the packet must reach ICMP)", got)
	}
	if got := icmp.V6.PacketsReceived.EchoRequest.Value(); got != 1 {
		t.Errorf("ICMPv6 echo requests received = %d, want 1", got)
	}
	if v4, v6 := icmp.V4.PacketsSent.EchoReply.Value(), icmp.V6.PacketsSent.EchoReply.Value(); v4 != 0 || v6 != 0 {
		t.Errorf("echo replies sent v4=%d v6=%d, want 0", v4, v6)
	}
}

func TestNonUnicastDropped(t *testing.T) {
	st, link, cnt := rawEnv(t)
	for _, dst := range []string{"224.0.0.251", "239.255.255.250", "255.255.255.255"} {
		inject(link, ipv4.ProtocolNumber, ipv4Packet(netip.MustParseAddr(dst), header.UDPProtocolNumber,
			udpDatagram(netpair.AppV4, netip.MustParseAddr(dst), 5353, []byte("mdns"))))
	}
	ff := netip.MustParseAddr("ff02::fb")
	inject(link, ipv6.ProtocolNumber, ipv6Packet(ff, header.UDPProtocolNumber, udpDatagram(netpair.AppV6, ff, 5353, []byte("mdns"))))
	assertNoOutput(t, link)
	if got := cnt.NonUnicastDropped.Load(); got != 4 {
		t.Errorf("NonUnicastDropped = %d, want 4", got)
	}
	st.mu.Lock()
	n := len(st.udpAssocs)
	st.mu.Unlock()
	if n != 0 {
		t.Errorf("%d UDP associations created for non-unicast destinations", n)
	}
	// A unicast datagram does reach the forwarder (control).
	inject(link, ipv4.ProtocolNumber, ipv4Packet(remoteV4, header.UDPProtocolNumber,
		udpDatagram(netpair.AppV4, remoteV4, 9, []byte("x"))))
	waitFor(t, "unicast dial attempt", time.Second, func() bool { return cnt.DialErrors.Load() == 1 })
}

func TestFilterLinkWriteErrorIsReportedOnce(t *testing.T) {
	child := channel.New(4, 1500, "")
	var calls atomic.Int32
	f := newFilterLink(child, &Counters{}, func(tcpip.Error) { calls.Add(1) })
	child.Close() // writes now fail with a non-transient error
	for range 2 * maxWriteFailures {
		pkt := gstack.NewPacketBuffer(gstack.PacketBufferOptions{Payload: buffer.MakeWithData(make([]byte, 40))})
		var pl gstack.PacketBufferList
		pl.PushBack(pkt)
		_, _ = f.WritePackets(pl)
		pkt.DecRef()
	}
	if got := calls.Load(); got != 1 {
		t.Errorf("onWriteError calls = %d, want 1", got)
	}
}

func TestResetUpstream(t *testing.T) {
	tsrv, usrv := echoTCP(t), echoUDP(t)
	e := newEnv(t, Config{})
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write([]byte("a")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(c, make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, usrv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	udpRoundTrip(t, u, []byte("u"))

	e.st.ResetUpstream()

	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, err = c.Read(make([]byte, 1))
	if err == nil || errors.Is(err, io.EOF) || isTimeout(err) {
		t.Fatalf("app read after reset = %v, want a connection reset", err)
	}
	waitFor(t, "flows closed", 2*time.Second, func() bool {
		return e.cnt.TCPActive.Load() == 0 && e.cnt.UDPActive.Load() == 0
	})
	// New flows work on the "new network".
	c2, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
	if err != nil {
		t.Fatalf("dial after reset: %v", err)
	}
	_ = c2.Close()
	udpRoundTrip(t, u, []byte("u2"))
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

func TestTCPIdleSweeper(t *testing.T) {
	srv := echoTCP(t)
	e := newEnv(t, Config{TCPIdleTimeout: 200 * time.Millisecond, SweepInterval: 50 * time.Millisecond})
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	start := time.Now()
	_, err = c.Read(make([]byte, 1))
	if err == nil || isTimeout(err) {
		t.Fatalf("read on idle flow = %v, want a reset", err)
	}
	if d := time.Since(start); d < 150*time.Millisecond {
		t.Errorf("idle flow closed after %v, before its timeout", d)
	}
	waitFor(t, "flow closed", time.Second, func() bool { return e.cnt.TCPActive.Load() == 0 })
}

type panicDialer struct{ upstream.Dialer }

func (panicDialer) DialTCP(context.Context, netip.AddrPort) (net.Conn, error) {
	panic("boom")
}

func TestPanicInFlowIsRecovered(t *testing.T) {
	srv := echoUDP(t)
	var panics atomic.Int32
	e := newEnv(t, Config{
		Dialer:  panicDialer{loopbackDialer(allowAll)},
		OnPanic: func(component string) { panics.Add(1) },
	})
	if c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, 80)); err == nil {
		_ = c.Close()
		t.Fatal("dial succeeded")
	}
	if got := panics.Load(); got != 1 {
		t.Errorf("OnPanic calls = %d, want 1", got)
	}
	// The engine keeps forwarding.
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	udpRoundTrip(t, u, []byte("still alive"))
}

// TestCloseWithActiveFlows: Close ends every goroutine (goleak) while TCP
// transfers and UDP associations are in progress.
func TestCloseWithActiveFlows(t *testing.T) {
	tsrv, usrv := echoTCP(t), echoUDP(t)
	e := newEnv(t, Config{})
	var conns []net.Conn
	for range 10 {
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tsrv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		conns = append(conns, c)
	}
	var wg sync.WaitGroup
	for _, c := range conns {
		wg.Add(2)
		go func() { defer wg.Done(); _, _ = io.Copy(c, zeroReader{}) }()
		go func() { defer wg.Done(); _, _ = io.Copy(io.Discard, c) }()
	}
	for range 5 {
		u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV6, usrv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		conns = append(conns, u)
		udpRoundTrip(t, u, []byte("open"))
	}
	waitFor(t, "traffic", 5*time.Second, func() bool { return e.cnt.BytesDown.Load() > 1<<20 })

	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := e.st.Close(ctx); err != nil {
		t.Fatalf("Close: %v", err)
	}
	t.Logf("Close with 10 TCP transfers and 5 UDP associations took %v", time.Since(start))
	e.close()
	for _, c := range conns {
		_ = c.Close()
	}
	wg.Wait()
	tsrv.Close()
	usrv.Close()
	goleak.VerifyNone(t)
}

type zeroReader struct{}

func (zeroReader) Read(p []byte) (int, error) {
	clear(p)
	return len(p), nil
}

// BenchmarkTCPForward measures app -> engine -> loopback upload throughput
// of a single TCP connection, entirely in memory, with flow tracking and
// OwnerUID enabled as in production (M1-P3).
func BenchmarkTCPForward(b *testing.B) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		b.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	received := make(chan int64, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			received <- -1
			return
		}
		n, _ := io.Copy(io.Discard, c)
		_ = c.Close()
		received <- n
	}()
	e, _, _ := newFlowEnv(b, Config{}, flow.DefaultUpdateInterval)
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, ln.Addr().(*net.TCPAddr).AddrPort().Port()))
	if err != nil {
		b.Fatal(err)
	}
	chunk := make([]byte, 64<<10)
	b.SetBytes(int64(len(chunk)))
	b.ResetTimer()
	for b.Loop() {
		if _, err := c.Write(chunk); err != nil {
			b.Fatal(err)
		}
	}
	_ = c.(interface{ CloseWrite() error }).CloseWrite()
	n := <-received
	b.StopTimer()
	_ = c.Close()
	if n <= 0 {
		b.Fatalf("server received %d bytes", n)
	}
}

// lockCheckLink stands in for fdbased: detaching it waits for its
// dispatcher, and that dispatcher needs the stack mutex for reading, as
// fdbased's inline delivery does when it answers a segment of an aborted
// flow with a RST (replyWithReset -> FindNICNameFromID).
type lockCheckLink struct {
	*channel.Endpoint
	s *gstack.Stack

	mu       sync.Mutex
	attached bool
	detaches int
	blocked  bool
}

func (l *lockCheckLink) Attach(d gstack.NetworkDispatcher) {
	l.mu.Lock()
	wasAttached := l.attached
	l.attached = d != nil
	s := l.s
	l.mu.Unlock()
	if d == nil && wasAttached {
		done := make(chan struct{})
		go func() {
			defer close(done)
			_ = s.FindNICNameFromID(nicID)
		}()
		blocked := false
		select {
		case <-done:
		case <-time.After(time.Second):
			blocked = true // the stack mutex is held by the detacher
		}
		l.mu.Lock()
		l.detaches++
		l.blocked = l.blocked || blocked
		l.mu.Unlock()
	}
	l.Endpoint.Attach(d)
}

// TestCloseDetachesLinkOutsideStackLock is the deterministic version of the
// CI hang of 2026-11-27 (Stop never returned): Close must stop the link
// dispatcher before gStack.Destroy, which detaches the link with the stack
// mutex held.
func TestCloseDetachesLinkOutsideStackLock(t *testing.T) {
	link := &lockCheckLink{Endpoint: channel.New(16, 1500, "")}
	st, err := New(Config{Link: link, Dialer: failDialer{err: syscall.ENETUNREACH}, Counters: &Counters{}})
	if err != nil {
		t.Fatal(err)
	}
	link.mu.Lock()
	link.s = st.s
	link.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := st.Close(ctx); err != nil {
		t.Fatalf("Close: %v", err)
	}
	link.mu.Lock()
	defer link.mu.Unlock()
	if link.detaches != 1 {
		t.Errorf("link detached %d times, want 1", link.detaches)
	}
	if link.blocked {
		t.Error("the link was detached while the gVisor stack mutex was held: an inline dispatcher would deadlock")
	}
}
