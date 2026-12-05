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

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// udpAssoc is a forwarded UDP association (one app 5-tuple, ADR-019): a
// connected gVisor endpoint on the app side, a connected protected socket
// upstream.
type udpAssoc struct {
	st      *Stack
	src     netip.AddrPort
	dst     netip.AddrPort
	start   time.Time
	app     *gonet.UDPConn
	timeout time.Duration
	// retry is the negative entry being retried (udpneg.go), nil for a
	// first attempt.
	retry *udpNeg

	lastActive atomic.Int64

	mu     sync.Mutex
	up     net.Conn
	rec    *flow.Record
	closed bool
	// reason is why the association ended (first cause wins).
	reason flow.Reason
}

// handleUDP runs on the link dispatcher goroutine for the first packet of
// every new 5-tuple: it must not block. It creates the app-side endpoint
// (which queues the packet) and hands the UID lookup and the upstream dial
// to a goroutine. It always returns true, so the stack never sends ICMP
// port unreachable.
func (st *Stack) handleUDP(r *udp.ForwarderRequest) (handled bool) {
	defer st.recoverFlow("udp", nil)
	handled = true

	id := r.ID()
	dst := destination(id)
	timeout := st.cfg.UDPIdleTimeout
	if dst.Port() == 53 {
		timeout = st.cfg.DNSIdleTimeout
	}

	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing {
		return
	}
	if st.isFakeDNS(dst.Addr()) {
		st.handleFakeDNSUDP(r, dst)
		return
	}
	src := source(id)
	retry, drop := st.udpNegCheck(udpKey{src, dst})
	if drop {
		return // the last dial of this 5-tuple failed: wait for the retry time
	}
	if len(st.udpAssocs)+st.dnsUDP >= st.cfg.MaxUDPAssociations {
		st.cnt.UDPDropped.Add(1)
		return
	}
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		st.log.Debug("udp endpoint failed", "dst", dst, "err", err)
		return
	}
	if retry != nil {
		retry.retrying = true
	}
	a := &udpAssoc{
		st: st, src: src, dst: dst, start: st.cfg.Flows.Now(),
		app: gonet.NewUDPConn(&wq, ep), timeout: timeout, retry: retry,
	}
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
		a.close(flow.ReasonError) // no-op if already closed with a reason
		st.mu.Lock()
		delete(st.udpAssocs, a)
		st.mu.Unlock()
	}()
	defer st.recoverFlow("udp", func() {
		a.close(flow.ReasonError)
		if a.retry != nil {
			// Never leave the entry marked as being retried: its
			// datagrams would be dropped until a network change.
			st.udpNegDone(a.retry)
		}
	})

	open := flow.Open{Proto: flow.ProtoUDP, Src: a.src, Dst: a.dst, Start: a.start, Meta: st.dnsMeta(a.dst)}
	if a.retry == nil {
		// Before the dial (ADR-041): the app socket of a short exchange
		// (a DNS query) may be gone by the time the dial returns. A retry
		// after a failed dial asks only if the dial succeeds (below): a
		// failed retry emits nothing and needs no UID.
		open.UID = st.ownerUID(open)
	}
	ctx, cancel := context.WithTimeout(gen, st.cfg.TCPDialTimeout)
	up, err := st.cfg.Dialer.DialUDP(ctx, a.dst)
	cancel()
	if err != nil {
		st.countDialError(a.dst, err)
		st.log.Debug("udp dial failed", "dst", a.dst, "err", err)
		a.dialFailed(gen, open, err)
		return
	}
	if a.retry != nil {
		st.udpNegDone(a.retry)
		// The app has just sent a datagram from this socket: one binder
		// call per successful retry, so the UID is the current owner even
		// if the first attempt got -1.
		open.UID = st.ownerUID(open)
	}
	if !a.setUp(up, open) {
		return
	}
	st.cnt.UDPOpened.Add(1)
	st.cnt.UDPActive.Add(1)
	defer st.cnt.UDPActive.Add(-1)

	rec := a.rec
	// The DNS of an app towards another server is observed (ADR-039
	// point 4): a query is noted before it is forwarded (its answer may
	// come back before the write returns), a response examined after.
	var onQuery, onResponse func([]byte)
	if pf := st.passiveDNS(a.dst, rec, open.UID); pf != nil {
		onQuery, onResponse = pf.Query, pf.Response
	}
	downDone := make(chan struct{})
	st.wg.Add(1)
	go func() {
		defer st.wg.Done()
		defer close(downDone)
		defer st.recoverFlow("udp", func() { a.close(flow.ReasonError) })
		a.pump(a.app, up, &st.cnt.BytesDown, rec.AddDown, nil, onResponse)
	}()
	a.pump(up, a.app, &st.cnt.BytesUp, rec.AddUp, onQuery, nil)
	<-downDone
}

// passiveDNS returns the observer of a UDP flow towards port 53 of a
// server other than the fake DNS (which never gets here), nil for any
// other flow or without an observer.
func (st *Stack) passiveDNS(dst netip.AddrPort, rec *flow.Record, uid int32) *dns.PassiveFlow {
	if dst.Port() != dnsPort || st.cfg.Names == nil || rec == nil {
		return nil
	}
	return st.cfg.Names.Passive(rec.ID, uid)
}

// dialFailed reports the failed dial, unless the association was closed
// meanwhile (stop or network change): then the flow is reported with that
// reason. A real failure (not a cancellation) also records a negative
// entry for the 5-tuple; a failed retry only updates it, without events
// (one failed flow per 5-tuple, finding 13).
func (a *udpAssoc) dialFailed(gen context.Context, o flow.Open, err error) {
	st := a.st
	a.mu.Lock()
	closed, reason := a.closed, a.reason
	a.mu.Unlock()
	cancelled := closed || gen.Err() != nil
	switch {
	case cancelled && a.retry != nil:
		st.udpNegDone(a.retry)
	case cancelled:
		if closed {
			st.cfg.Flows.Failed(o, reason, "")
		} else {
			st.reportDialFailure(gen, o, err)
		}
	default:
		st.udpNegFailed(udpKey{a.src, a.dst}, a.retry)
		if a.retry == nil {
			st.reportDialFailure(gen, o, err)
		}
	}
}

// setUp stores the upstream socket and opens the flow record; it returns
// false (and closes up) if the association was closed while dialing, in
// which case the flow is reported as never opened, with the close reason.
func (a *udpAssoc) setUp(up net.Conn, o flow.Open) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		_ = up.Close()
		a.st.cfg.Flows.Failed(o, a.reason, "")
		return false
	}
	a.up = up
	a.rec = a.st.cfg.Flows.Open(o)
	return true
}

// pump copies datagrams from src to dst until an error or the idle timeout,
// then closes the association (which also ends the other direction).
// before and after, if not nil, see every datagram just before and once
// it has been written.
func (a *udpAssoc) pump(dst, src net.Conn, total *atomic.Int64, count func(int), before, after func([]byte)) {
	reason := flow.ReasonError
	defer func() { a.close(reason) }()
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
			goOn, idle := a.keepGoing(src, err)
			if !goOn {
				if idle {
					reason = flow.ReasonIdle
				}
				return
			}
			continue
		}
		a.lastActive.Store(a.st.now())
		if before != nil {
			before(buf[:n])
		}
		if _, err := dst.Write(buf[:n]); err != nil && !errors.Is(err, syscall.ECONNREFUSED) {
			return
		}
		total.Add(int64(n))
		count(n)
		if after != nil {
			after(buf[:n])
		}
	}
}

// keepGoing decides whether a read error ends the association (idle tells
// whether it ended for the idle timeout). ICMP port unreachable reported
// on the connected upstream socket is ignored. On a deadline the
// association ends only if neither direction has seen traffic for the
// whole idle timeout; otherwise the deadline is moved forward.
func (a *udpAssoc) keepGoing(src net.Conn, err error) (goOn, idle bool) {
	if errors.Is(err, syscall.ECONNREFUSED) {
		return true, false
	}
	var ne net.Error
	if !errors.As(err, &ne) || !ne.Timeout() {
		return false, false
	}
	remaining := a.timeout - time.Duration(a.st.now()-a.lastActive.Load())
	if remaining <= 0 {
		return false, true
	}
	return src.SetReadDeadline(time.Now().Add(remaining)) == nil, false
}

// close ends the association with reason (the first cause wins) and
// closes its flow record. Safe to call concurrently and more than once.
func (a *udpAssoc) close(reason flow.Reason) {
	a.mu.Lock()
	if a.closed {
		a.mu.Unlock()
		return
	}
	a.closed = true
	a.reason = reason
	_ = a.app.Close()
	if a.up != nil {
		_ = a.up.Close()
	}
	rec := a.rec
	a.mu.Unlock()
	rec.Close(reason, "")
}
