// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// tcpFlow is a forwarded TCP connection: the app side is a gVisor endpoint,
// the upstream side a protected socket.
type tcpFlow struct {
	st  *Stack
	gen context.Context
	ep  tcpip.Endpoint
	app *gonet.TCPConn
	up  net.Conn

	// lastActive is the monotonic time (Stack.now) of the last payload
	// byte in either direction.
	lastActive atomic.Int64

	mu     sync.Mutex
	closed bool
}

// handleTCP runs on a goroutine started by the gVisor forwarder for every
// new SYN. Dial-first (ADR-012): the upstream connection is opened before
// the handshake with the app; if it fails the app gets a RST at once.
func (st *Stack) handleTCP(r *tcp.ForwarderRequest) {
	gen, ok := st.enter()
	if !ok {
		r.Complete(true)
		return
	}
	defer st.wg.Done()
	completed := false
	defer func() {
		if !completed {
			r.Complete(true)
		}
	}()
	defer st.recoverFlow("tcp", nil)

	dst := destination(r.ID())
	ctx, cancel := context.WithTimeout(gen, st.cfg.TCPDialTimeout)
	up, err := st.cfg.Dialer.DialTCP(ctx, dst)
	cancel()
	if err != nil {
		st.countDialError(dst, err)
		st.log.Debug("tcp dial failed", "dst", dst, "err", err)
		return // deferred Complete(true): RST to the app
	}

	var wq waiter.Queue
	ep, terr := r.CreateEndpoint(&wq)
	if terr != nil {
		_ = up.Close()
		st.log.Debug("tcp handshake with app failed", "dst", dst, "err", terr)
		return
	}
	r.Complete(false)
	completed = true

	f := &tcpFlow{st: st, gen: gen, ep: ep, app: gonet.NewTCPConn(&wq, ep), up: up}
	f.lastActive.Store(st.now())
	if !st.addFlow(f) {
		f.abort()
		f.finish()
		return
	}
	st.cnt.TCPOpened.Add(1)
	st.cnt.TCPActive.Add(1)
	defer func() {
		st.removeFlow(f)
		st.cnt.TCPActive.Add(-1)
		f.finish()
	}()

	// Two copy goroutines per flow: this one (app -> upstream) and one more.
	downDone := make(chan struct{})
	st.wg.Add(1)
	go func() {
		defer st.wg.Done()
		defer close(downDone)
		defer st.recoverFlow("tcp", f.abort)
		f.copy(f.app, f.up, &st.cnt.BytesDown)
	}()
	f.copy(f.up, f.app, &st.cnt.BytesUp)
	// A half-closed flow stays open until the other direction ends too.
	<-downDone
}

// copy moves data from src to dst. On EOF it propagates the half-close; on
// any other error it aborts the flow (RST to both sides).
func (f *tcpFlow) copy(dst, src net.Conn, counter *atomic.Int64) {
	bp := getBuf()
	defer putBuf(bp)
	buf := *bp
	for {
		n, rerr := src.Read(buf)
		if n > 0 {
			f.lastActive.Store(f.st.now())
			if _, werr := dst.Write(buf[:n]); werr != nil {
				f.abort()
				return
			}
			counter.Add(int64(n))
		}
		if rerr != nil {
			if errors.Is(rerr, io.EOF) {
				closeWrite(dst)
				return
			}
			f.abort()
			return
		}
	}
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
		return
	}
	_ = c.Close()
}

// abort resets both sides: RST to the app, RST (linger 0) upstream. Safe to
// call concurrently and more than once.
func (f *tcpFlow) abort() {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	f.ep.Abort()
	if l, ok := f.up.(interface{ SetLinger(int) error }); ok {
		_ = l.SetLinger(0)
	}
	_ = f.up.Close()
}

// finish releases both sides once the copy goroutines are done.
func (f *tcpFlow) finish() {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	f.closed = true
	_ = f.app.Close()
	_ = f.up.Close()
}

// addFlow registers f for the sweeper, ResetUpstream and Close. It returns
// false if the stack is closing (the caller aborts the flow).
func (st *Stack) addFlow(f *tcpFlow) bool {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing || f.gen.Err() != nil {
		return false
	}
	st.tcpFlows[f] = struct{}{}
	if len(st.tcpFlows) == 1 {
		select {
		case st.sweepKick <- struct{}{}:
		default:
		}
	}
	return true
}

func (st *Stack) removeFlow(f *tcpFlow) {
	st.mu.Lock()
	delete(st.tcpFlows, f)
	st.mu.Unlock()
}

// sweepTCP closes connections idle for longer than TCPIdleTimeout. It is
// the only timer for all TCP flows, and it sleeps while there are none.
func (st *Stack) sweepTCP() {
	defer st.wg.Done()
	defer st.recoverFlow("tcp-sweeper", nil)
	for {
		st.mu.Lock()
		empty := len(st.tcpFlows) == 0
		st.mu.Unlock()
		if empty {
			select {
			case <-st.sweepKick:
			case <-st.sweepStop:
				return
			}
		}
		t := time.NewTimer(st.cfg.SweepInterval)
		select {
		case <-t.C:
		case <-st.sweepStop:
			t.Stop()
			return
		}
		st.sweepOnce()
	}
}

func (st *Stack) sweepOnce() {
	limit := st.now() - int64(st.cfg.TCPIdleTimeout)
	var idle []*tcpFlow
	st.mu.Lock()
	for f := range st.tcpFlows {
		if f.lastActive.Load() <= limit {
			idle = append(idle, f)
		}
	}
	st.mu.Unlock()
	for _, f := range idle {
		f.abort()
	}
	if len(idle) > 0 {
		st.log.Debug("tcp idle flows closed", "n", len(idle))
	}
}
