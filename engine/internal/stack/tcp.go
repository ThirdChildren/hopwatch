// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/waiter"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
)

// tcpFlow is a forwarded TCP connection: the app side is a gVisor endpoint,
// the upstream side a protected socket.
type tcpFlow struct {
	st  *Stack
	gen context.Context
	ep  tcpip.Endpoint
	app *gonet.TCPConn
	up  net.Conn
	rec *flow.Record

	// lastActive is the monotonic time (Stack.now) of the last payload
	// byte in either direction.
	lastActive atomic.Int64

	mu     sync.Mutex
	closed bool
	// reason is why the flow was aborted (first cause wins); empty if both
	// directions ended with a FIN.
	reason flow.Reason
}

// handleTCP runs on a goroutine started by the gVisor forwarder for every
// new SYN. Dial-first (ADR-012): the upstream connection is opened before
// the handshake with the app; if it fails the app gets a RST at once. The
// owner UID is resolved in parallel with the dial and awaited before the
// handshake or the RST, while the app socket still exists (ADR-041).
func (st *Stack) handleTCP(r *tcp.ForwarderRequest) {
	gen, ok := st.enter()
	if !ok {
		r.Complete(true)
		return
	}
	defer st.wg.Done()
	id := r.ID()
	if dst := destination(id); st.isFakeDNS(dst.Addr()) {
		defer st.recoverFlow("dns", nil)
		st.handleFakeDNSTCP(r, dst)
		return
	}
	completed := false
	defer func() {
		if !completed {
			r.Complete(true)
		}
	}()
	defer st.recoverFlow("tcp", nil)

	open := flow.Open{Proto: flow.ProtoTCP, Src: source(id), Dst: destination(id), Start: st.cfg.Flows.Now()}
	open.Meta = st.dnsMeta(open.Dst)
	uid := st.lookupUID(open)
	ctx, cancel := context.WithTimeout(gen, st.cfg.TCPDialTimeout)
	up, err := st.cfg.Dialer.DialTCP(ctx, open.Dst)
	cancel()
	open.UID = uid.wait()
	if err != nil {
		st.countDialError(open.Dst, err)
		st.log.Debug("tcp dial failed", "dst", open.Dst, "err", err)
		st.reportDialFailure(gen, open, err)
		return // deferred Complete(true): RST to the app
	}

	// flow_open goes out before the handshake completes, so it precedes
	// every byte of the flow (ADR-063).
	rec := st.cfg.Flows.Open(open)
	var wq waiter.Queue
	ep, terr := r.CreateEndpoint(&wq)
	if terr != nil {
		_ = up.Close()
		st.log.Debug("tcp handshake with app failed", "dst", open.Dst, "err", terr)
		rec.Close(flow.ReasonError, "")
		return
	}
	r.Complete(false)
	completed = true

	f := &tcpFlow{st: st, gen: gen, ep: ep, app: gonet.NewTCPConn(&wq, ep), up: up, rec: rec}
	f.lastActive.Store(st.now())
	if !st.addFlow(f) {
		f.abort(genReason(gen))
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
		defer st.recoverFlow("tcp", func() { f.abort(flow.ReasonError) })
		f.copy(f.app, f.up, &st.cnt.BytesDown, f.rec.AddDown, nil)
	}()
	// The app -> upstream direction also names the flow (ADR-042).
	var sn *sniff.Sniffer
	if rec != nil {
		s := sniff.New(open.Dst.Port())
		sn = &s
	}
	f.copy(f.up, f.app, &st.cnt.BytesUp, f.rec.AddUp, sn)
	// A half-closed flow stays open until the other direction ends too.
	<-downDone
}

// copy moves data from src to dst. On EOF it propagates the half-close; on
// any other error it aborts the flow (RST to both sides). Every chunk is
// counted in the stack total and, through count, in the flow record. If sn
// is not nil, every chunk is also handed to it after being written, until
// its outcome is final: the data is never held back for it.
func (f *tcpFlow) copy(dst, src net.Conn, total *atomic.Int64, count func(int), sn *sniff.Sniffer) {
	bp := getBuf()
	defer putBuf(bp)
	buf := *bp
	for {
		n, rerr := src.Read(buf)
		if n > 0 {
			f.lastActive.Store(f.st.now())
			if _, werr := dst.Write(buf[:n]); werr != nil {
				f.abort(errorReason(werr))
				return
			}
			total.Add(int64(n))
			count(n)
			if sn != nil && !f.observe(sn, buf[:n]) {
				sn = nil
			}
		}
		if rerr != nil {
			if errors.Is(rerr, io.EOF) {
				closeWrite(dst)
				return
			}
			f.abort(errorReason(rerr))
			return
		}
	}
}

// observe hands a forwarded chunk to the sniffer and names the flow once
// the outcome is final. It returns false when the sniffer is done; a panic
// in the parser only ends sniffing, never the flow.
func (f *tcpFlow) observe(sn *sniff.Sniffer, p []byte) (more bool) {
	defer func() {
		if r := recover(); r != nil {
			more = false
			f.st.log.Error("recovered panic in flow", "component", "sniff")
			if f.st.cfg.OnPanic != nil {
				f.st.cfg.OnPanic("sniff")
			}
		}
	}()
	if !sn.Feed(p) {
		return true
	}
	nameFlow(f.rec, sn.Result(), f.st.cfg.Names)
	return false
}

// nameFlow reports a sniffer outcome on the flow record (ADR-042,
// ADR-075). First, a flow that had no name of the IP->name cache at open
// looks it up again (the answer may have come after the SYN): it goes to
// dnsName, and becomes the domain only if the flow has none. Then ALPN and
// ECH for a ClientHello, and the name with priority sni > http > sni_outer
// > dns. With ECH the outer server_name is always kept as sniOuter; if it
// is a known ECH front it is reported as echFront (usually not the
// destination) and the domain is left alone, otherwise it names the flow
// as sni_outer, over a name of the DNS (with GREASE ECH, the common case,
// it is the real name, while the DNS name is deduced from the address).
// A front learnt from DNS answers that is the DNS name of the destination
// itself does not hide another name: it names the flow as sni_outer
// (finding 44 of docs/plans/M1.md §13, ADR-081). names may be nil
// (the curated fronts are still known).
func nameFlow(rec *flow.Record, res sniff.Result, names *dns.Observer) {
	if rec == nil {
		return
	}
	m := rec.Meta()
	if m.DNSName == "" {
		if name := names.Lookup(rec.Dst.Addr()); name != "" {
			rec.SetDNSName(name)
			m.DNSName = name
		}
	}
	switch res.Proto {
	case sniff.TLS:
		rec.SetTLS(res.ALPN, res.ECH)
		switch {
		case res.Host == "":
		case !res.ECH:
			rec.SetDomain(res.Host, flow.DomainSNI)
		default:
			rec.SetSNIOuter(res.Host)
			switch kind := names.Front(res.Host); {
			case kind == dns.FrontCurated, kind == dns.FrontLearned && res.Host != m.DNSName:
				rec.SetECHFront(res.Host)
			default:
				rec.SetDomain(res.Host, flow.DomainSNIOuter)
			}
		}
	case sniff.HTTP:
		if res.Host != "" {
			rec.SetDomain(res.Host, flow.DomainHTTP)
		}
	}
}

// resetError is the message of gVisor's ErrConnectionReset, as returned by
// gonet (which flattens tcpip errors into errors.New(err.String())).
var resetError = (&tcpip.ErrConnectionReset{}).String()

// errorReason classifies a read or write error of a flow: a reset by
// either side is "rst", anything else "error".
func errorReason(err error) flow.Reason {
	if errors.Is(err, syscall.ECONNRESET) || errors.Is(err, syscall.EPIPE) {
		return flow.ReasonRST
	}
	var oe *net.OpError
	if errors.As(err, &oe) && oe.Err != nil && oe.Err.Error() == resetError {
		return flow.ReasonRST
	}
	return flow.ReasonError
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
		return
	}
	_ = c.Close()
}

// abort resets both sides: RST to the app, RST (linger 0) upstream. Safe to
// call concurrently and more than once; the first reason is the one
// reported in flow_close.
func (f *tcpFlow) abort(reason flow.Reason) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	if f.reason == "" {
		f.reason = reason
	}
	f.ep.Abort()
	if l, ok := f.up.(interface{ SetLinger(int) error }); ok {
		_ = l.SetLinger(0)
	}
	_ = f.up.Close()
}

// finish releases both sides once the copy goroutines are done, and closes
// the flow record: "fin" unless the flow was aborted.
func (f *tcpFlow) finish() {
	f.mu.Lock()
	if f.closed {
		f.mu.Unlock()
		return
	}
	f.closed = true
	_ = f.app.Close()
	_ = f.up.Close()
	reason := f.reason
	f.mu.Unlock()
	if reason == "" {
		reason = flow.ReasonFIN
	}
	f.rec.Close(reason, "")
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
		f.abort(flow.ReasonIdle)
	}
	if len(idle) > 0 {
		st.log.Debug("tcp idle flows closed", "n", len(idle))
	}
}
