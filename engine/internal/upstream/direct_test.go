// SPDX-License-Identifier: GPL-3.0-or-later

package upstream

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

// protectProbe records, for every socket handed to Protect, whether the
// socket was still unconnected at that moment (getpeername fails with
// ENOTCONN), and answers with result.
type protectProbe struct {
	result bool

	mu          sync.Mutex
	calls       int
	notConnSeen int
}

func (p *protectProbe) protect(fd int) bool {
	_, err := unix.Getpeername(fd)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.calls++
	if errors.Is(err, unix.ENOTCONN) {
		p.notConnSeen++
	}
	return p.result
}

func (p *protectProbe) counts() (calls, notConn int) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.calls, p.notConnSeen
}

func tcpListener(t *testing.T) (*net.TCPListener, netip.AddrPort) {
	t.Helper()
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	return ln, ln.Addr().(*net.TCPAddr).AddrPort()
}

// TestProtectFalseNoConnectTCP is the routing-loop guard of ADR-014: when
// Protect refuses, the dial fails with ErrProtect and connect() is never
// issued, so the listener never sees a connection.
func TestProtectFalseNoConnectTCP(t *testing.T) {
	ln, addr := tcpListener(t)
	p := &protectProbe{result: false}
	d := NewDirect(p.protect)

	c, err := d.DialTCP(context.Background(), addr)
	if err == nil {
		_ = c.Close()
		t.Fatal("DialTCP succeeded with Protect=false")
	}
	if !errors.Is(err, ErrProtect) {
		t.Fatalf("DialTCP error = %v, want ErrProtect", err)
	}
	calls, notConn := p.counts()
	if calls != 1 || notConn != 1 {
		t.Fatalf("Protect calls = %d (unconnected %d), want 1 (1)", calls, notConn)
	}
	// No connection may reach the listener (no connect() was issued).
	_ = ln.SetDeadline(time.Now().Add(150 * time.Millisecond))
	if conn, err := ln.Accept(); err == nil {
		_ = conn.Close()
		t.Fatal("listener accepted a connection although Protect returned false")
	}
}

func TestProtectFalseNoConnectUDP(t *testing.T) {
	p := &protectProbe{result: false}
	d := NewDirect(p.protect)
	c, err := d.DialUDP(context.Background(), netip.MustParseAddrPort("127.0.0.1:9"))
	if err == nil {
		_ = c.Close()
		t.Fatal("DialUDP succeeded with Protect=false")
	}
	if !errors.Is(err, ErrProtect) {
		t.Fatalf("DialUDP error = %v, want ErrProtect", err)
	}
	if calls, notConn := p.counts(); calls != 1 || notConn != 1 {
		t.Fatalf("Protect calls = %d (unconnected %d), want 1 (1)", calls, notConn)
	}
}

// TestProtectBeforeConnect checks the success path: Protect runs exactly
// once per socket, before connect(), and the dial then succeeds.
func TestProtectBeforeConnect(t *testing.T) {
	ln, addr := tcpListener(t)
	go func() {
		if c, err := ln.Accept(); err == nil {
			_ = c.Close()
		}
	}()
	p := &protectProbe{result: true}
	d := NewDirect(p.protect)

	c, err := d.DialTCP(context.Background(), addr)
	if err != nil {
		t.Fatalf("DialTCP: %v", err)
	}
	_ = c.Close()

	uc, err := d.DialUDP(context.Background(), netip.MustParseAddrPort("127.0.0.1:9"))
	if err != nil {
		t.Fatalf("DialUDP: %v", err)
	}
	_ = uc.Close()

	if calls, notConn := p.counts(); calls != 2 || notConn != 2 {
		t.Fatalf("Protect calls = %d (unconnected %d), want 2 (2)", calls, notConn)
	}
}

func TestTCPKeepAlive(t *testing.T) {
	ln, addr := tcpListener(t)
	go func() {
		if c, err := ln.Accept(); err == nil {
			_ = c.Close()
		}
	}()
	d := NewDirect(func(int) bool { return true })
	c, err := d.DialTCP(context.Background(), addr)
	if err != nil {
		t.Fatalf("DialTCP: %v", err)
	}
	defer func() { _ = c.Close() }()
	rc, err := c.(syscall.Conn).SyscallConn()
	if err != nil {
		t.Fatalf("SyscallConn: %v", err)
	}
	var on, idle, intvl, cnt int
	var gerr error
	if err := rc.Control(func(fd uintptr) {
		get := func(level, opt int) int {
			v, err := unix.GetsockoptInt(int(fd), level, opt)
			if err != nil && gerr == nil {
				gerr = err
			}
			return v
		}
		on = get(unix.SOL_SOCKET, unix.SO_KEEPALIVE)
		idle = get(unix.IPPROTO_TCP, unix.TCP_KEEPIDLE)
		intvl = get(unix.IPPROTO_TCP, unix.TCP_KEEPINTVL)
		cnt = get(unix.IPPROTO_TCP, unix.TCP_KEEPCNT)
	}); err != nil {
		t.Fatalf("Control: %v", err)
	}
	if gerr != nil {
		t.Fatalf("getsockopt: %v", gerr)
	}
	if on != 1 || idle != 300 || intvl != 75 || cnt != 3 {
		t.Errorf("keepalive = (on %d, idle %d, intvl %d, cnt %d), want (1, 300, 75, 3)", on, idle, intvl, cnt)
	}
}

func TestDialHonoursContext(t *testing.T) {
	d := NewDirect(func(int) bool { return true })
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if c, err := d.DialTCP(ctx, netip.MustParseAddrPort("192.0.2.1:443")); err == nil {
		_ = c.Close()
		t.Fatal("DialTCP succeeded with a cancelled context")
	}
}
