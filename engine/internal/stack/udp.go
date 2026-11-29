// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// udpAssoc is a forwarded UDP association (one app 5-tuple, ADR-019): a
// connected gVisor endpoint on the app side, a connected protected socket
// upstream.
type udpAssoc struct {
	st      *Stack
	dst     netip.AddrPort
	app     *gonet.UDPConn
	timeout time.Duration

	lastActive atomic.Int64

	mu     sync.Mutex
	up     net.Conn
	closed bool
}

// handleUDP runs on the link dispatcher goroutine for the first packet of
// every new 5-tuple: it must not block. It creates the app-side endpoint
// (which queues the packet) and hands the upstream dial to a goroutine.
// It always returns true, so the stack never sends ICMP port unreachable.
func (st *Stack) handleUDP(r *udp.ForwarderRequest) (handled bool) {
	defer st.recoverFlow("udp", nil)
	handled = true

	dst := destination(r.ID())
	timeout := st.cfg.UDPIdleTimeout
	if dst.Port() == 53 {
		timeout = st.cfg.DNSIdleTimeout
	}

	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing {
		return
	}
	if len(st.udpAssocs) >= st.cfg.MaxUDPAssociations {
		st.cnt.UDPDropped.Add(1)
		return
	}
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		st.log.Debug("udp endpoint failed", "dst", dst, "err", err)
		return
	}
	a := &udpAssoc{st: st, dst: dst, app: gonet.NewUDPConn(&wq, ep), timeout: timeout}
	a.lastActive.Store(st.now())
	st.udpAssocs[a] = struct{}{}
	st.wg.Add(1)
	go a.run(st.gen)
	return
}

func (a *udpAssoc) run(gen context.Context) {
	st := a.st
	defer st.wg.Done()
	defer func() {
		a.close()
		st.mu.Lock()
		delete(st.udpAssocs, a)
		st.mu.Unlock()
	}()
	defer st.recoverFlow("udp", a.close)

	ctx, cancel := context.WithTimeout(gen, st.cfg.TCPDialTimeout)
	up, err := st.cfg.Dialer.DialUDP(ctx, a.dst)
	cancel()
	if err != nil {
		st.countDialError(a.dst, err)
		st.log.Debug("udp dial failed", "dst", a.dst, "err", err)
		return
	}
	if !a.setUp(up) {
		return
	}
	st.cnt.UDPOpened.Add(1)
	st.cnt.UDPActive.Add(1)
	defer st.cnt.UDPActive.Add(-1)

	downDone := make(chan struct{})
	st.wg.Add(1)
	go func() {
		defer st.wg.Done()
		defer close(downDone)
		defer st.recoverFlow("udp", a.close)
		a.pump(a.app, up, &st.cnt.BytesDown)
	}()
	a.pump(up, a.app, &st.cnt.BytesUp)
	<-downDone
}

// setUp stores the upstream socket; it returns false (and closes up) if the
// association was closed while dialing.
func (a *udpAssoc) setUp(up net.Conn) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		_ = up.Close()
		return false
	}
	a.up = up
	return true
}

// pump copies datagrams from src to dst until an error or the idle timeout,
// then closes the association (which also ends the other direction).
func (a *udpAssoc) pump(dst, src net.Conn, counter *atomic.Int64) {
	defer a.close()
	bp := getBuf()
	defer putBuf(bp)
	buf := *bp
	// The read deadline is armed once and re-armed only when it expires
	// (once per idle period, not per packet).
	if err := src.SetReadDeadline(time.Now().Add(a.timeout)); err != nil {
		return
	}
	for {
		n, err := src.Read(buf)
		if err != nil {
			if !a.keepGoing(src, err) {
				return
			}
			continue
		}
		a.lastActive.Store(a.st.now())
		if _, err := dst.Write(buf[:n]); err != nil && !errors.Is(err, syscall.ECONNREFUSED) {
			return
		}
		counter.Add(int64(n))
	}
}

// keepGoing decides whether a read error ends the association. ICMP port
// unreachable reported on the connected upstream socket is ignored. On a
// deadline the association ends only if neither direction has seen traffic
// for the whole idle timeout; otherwise the deadline is moved forward.
func (a *udpAssoc) keepGoing(src net.Conn, err error) bool {
	if errors.Is(err, syscall.ECONNREFUSED) {
		return true
	}
	var ne net.Error
	if !errors.As(err, &ne) || !ne.Timeout() {
		return false
	}
	remaining := a.timeout - time.Duration(a.st.now()-a.lastActive.Load())
	if remaining <= 0 {
		return false
	}
	return src.SetReadDeadline(time.Now().Add(remaining)) == nil
}

// close ends the association. Safe to call concurrently and more than once.
func (a *udpAssoc) close() {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		return
	}
	a.closed = true
	_ = a.app.Close()
	if a.up != nil {
		_ = a.up.Close()
	}
}
