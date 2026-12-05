// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"slices"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// DNS over TLS towards the configured resolver (RFC 7858, ADR-051).
//
// The forwarder opens its TCP sockets through upstream.Dialer (protected,
// ADR-028) and runs crypto/tls on them with tls.Client: never tls.Dial,
// which would open a socket of its own (guard of ADR-047). The certificate
// is always verified, against ServerName = the name of the resolver and
// the system trust anchors of Android (roots.go); there is no way to skip
// the verification. Sessions are never resumed: every handshake is a full
// one, so that a ticket cannot link two networks of the phone
// (ADR-079).
//
// One connection carries many queries in flight: each query gets an ID of
// the engine, the response gets the ID of the app back, responses may
// come out of order. A connection lives while it is used: it is closed
// after IdleTimeout without queries (no keepalive, no timer and no
// goroutine at rest), on Reset (network change), when the server changes
// and when the forwarder closes.
//
// A query has ForwardTimeout in all, less than the 5 s after which netd
// sends it again. The addresses of the resolver are tried from the last
// one that answered: the next one starts when an attempt fails, or while
// it is still connecting after Stagger. A connection is opened by a
// goroutine of its own, within ConnectTimeout, and is not abandoned when
// the query that started it gives up. A query that failed on every
// address opens a hold-down window: until it ends the queries fail at
// once (the Selector falls back or the relay answers SERVFAIL), then a
// single query at a time tries DoT again.

// Defaults of DoTOptions (ADR-051 point 3, ADR-079).
const (
	DefaultDoTConnectTimeout = 5 * time.Second
	DefaultDoTQueryTimeout   = 3 * time.Second
	DefaultDoTIdleTimeout    = 30 * time.Second
	DefaultDoTForwardTimeout = 4 * time.Second
	DefaultDoTStagger        = time.Second
	DefaultDoTHoldDown       = 20 * time.Second
	// DoTPort is the port of DNS over TLS (RFC 7858).
	DoTPort = 853
	// MaxDoTAddrs bounds the addresses of a resolver.
	MaxDoTAddrs = 4
	// maxRcodeAddrs bounds the addresses asked when the resolver answers
	// SERVFAIL, NOTIMP or REFUSED: the addresses of one DoT resolver are
	// the same anycast service, so a second opinion is worth one more
	// query, not a handshake with every address (ADR-079).
	maxRcodeAddrs = 2
)

// States of the DoT upstream (Stats.dotState, dns_upstream.state).
const (
	// DoTOff: DoT is not in use (dnsUpstream "network" or no fake DNS).
	DoTOff = "off"
	// DoTIdle: no connection open and no failure since the last success
	// (or since the resolver was configured).
	DoTIdle = "idle"
	// DoTOK: the last query succeeded, or a connection was established
	// (certificate verified) after a failure; a connection may be open.
	DoTOK = "ok"
	// DoTFailing: the last query failed on every address (a query that ran
	// out of time while a connection was being opened counts only if that
	// fails too).
	DoTFailing = "failing"
)

// Error classes of a failing DoT upstream (dns_upstream.err). They never
// carry an address or a name.
const (
	ErrClassTLSVerify    = "tls_verify"
	ErrClassTLSHandshake = "tls_handshake"
	ErrClassTimeout      = "timeout"
	ErrClassRefused      = "refused"
	ErrClassUnreachable  = "unreachable"
	ErrClassPermission   = "permission"
	ErrClassProtect      = "protect"
	ErrClassOther        = "other"
)

var (
	// errDoTOff is returned by Forward when no resolver is configured.
	errDoTOff = errors.New("dns: dot off")
	// errSuperseded: the resolver of the query was replaced or turned off,
	// or the forwarder closed, while the query was in flight. It is not a
	// failure of DoT: the Selector never falls back on it.
	errSuperseded = errors.New("dns: dot resolver changed")
	// errHoldDown: the query was not sent, DoT failed shortly before.
	errHoldDown = errors.New("dns: dot failing, query not sent")
	// errNoRoots: the trust anchors could not be read.
	errNoRoots = errors.New("dns: no trust anchors")
	// errReset: the connection was closed by Reset, SetServer or Close
	// while the query was using it.
	errReset = errors.New("dns: dot connection reset")
	// errConnectTimeout, errQueryTimeout and errForwardTimeout are the
	// causes of the timeouts.
	errConnectTimeout = errors.New("dns: dot connect timeout")
	errQueryTimeout   = errors.New("dns: dot query timeout")
	errForwardTimeout = errors.New("dns: dot forward timeout")
	// errIdle closes a connection unused for IdleTimeout.
	errIdle = errors.New("dns: dot connection idle")
	// errPanic ends an attempt or a dial that panicked.
	errPanic = errors.New("dns: dot panic")
)

// DoTError is the error of a failed DoT exchange, with its class.
type DoTError struct {
	Class string
	Err   error
}

func (e *DoTError) Error() string { return "dot " + e.Class + ": " + e.Err.Error() }
func (e *DoTError) Unwrap() error { return e.Err }

// DoTServer is a DoT resolver: the TLS name its certificate must match and
// its addresses (port 853 implied), in order of preference.
type DoTServer struct {
	Name  string
	Addrs []netip.Addr
}

// equal reports whether s and o are the same resolver (nil is off).
func (s *DoTServer) equal(o *DoTServer) bool {
	if s == nil || o == nil {
		return s == o
	}
	return s.Name == o.Name && slices.Equal(s.Addrs, o.Addrs)
}

// DoTOptions configure a DoTForwarder.
type DoTOptions struct {
	// Dialer opens the TCP connections (protected). Required.
	Dialer upstream.Dialer
	// Server is the initial resolver; nil is off.
	Server *DoTServer
	// Roots returns the trust anchors; nil is SystemRoots. Called at the
	// first handshake with a resolver.
	Roots func() *RootStore
	// Timeouts and windows; zero or negative values take the defaults.
	ConnectTimeout time.Duration
	QueryTimeout   time.Duration
	IdleTimeout    time.Duration
	ForwardTimeout time.Duration
	Stagger        time.Duration
	HoldDown       time.Duration
	// OnDialError, if not nil, is called for every failed dial (the engine
	// counts it in dialErrors or protectErrors); not for a dial cut off by
	// Reset, SetServer or Close.
	OnDialError func(netip.AddrPort, error)
	// OnState, if not nil, is called on every change of the state or of
	// the error class, in order, with a lock of the forwarder held: it must
	// not block nor call the forwarder.
	OnState func(state, errClass string)
	// Logger; discarded if nil. Above debug level it never receives the
	// name or the addresses of the resolver.
	Logger *slog.Logger

	clock clock // tests
}

// DoTForwarder sends queries over DNS over TLS. Safe for concurrent use.
type DoTForwarder struct {
	dialer         upstream.Dialer
	roots          func() *RootStore
	connectTimeout time.Duration
	queryTimeout   time.Duration
	idleTimeout    time.Duration
	forwardTimeout time.Duration
	stagger        time.Duration
	holdDown       time.Duration
	onDialError    func(netip.AddrPort, error)
	onState        func(string, string)
	log            *slog.Logger
	clock          clock

	mu sync.Mutex
	// srv is the current resolver, nil when off.
	srv *dotServer
	// epoch changes on Reset, SetServer and Close: a dial of an older
	// epoch is discarded, and the queries waiting for it dial again.
	epoch uint64
	// life is the context of the dials of the epoch, cancelled when it
	// ends.
	life       context.Context
	cancelLife context.CancelCauseFunc
	closed     bool
	state      string
	errClass   string
	// wg tracks the dial and reader goroutines.
	wg sync.WaitGroup

	queries    atomic.Int64
	failures   atomic.Int64
	handshakes atomic.Int64
}

// dotServer is the state of the current resolver. Its fields are guarded
// by DoTForwarder.mu.
type dotServer struct {
	cfg   DoTServer
	addrs []netip.AddrPort
	// tls is built at the first dial (the trust anchors are loaded
	// lazily).
	tls       *tls.Config
	conns     []*dotConn
	dials     []*dotDial
	preferred int
	// holdUntil, if not zero, ends the hold-down window opened by a query
	// that failed with the class holdClass; probing: a query is trying
	// DoT after the window.
	holdUntil time.Time
	holdClass string
	probing   bool
	// pendingFail: a query ran out of ForwardTimeout while a dial was in
	// progress; the outcome of the dials decides whether it was a failure
	// (a slow network is not a failing resolver).
	pendingFail bool
}

// dotDial is a connection being opened by a goroutine of its own; the
// queries for the same address wait for it.
type dotDial struct {
	done  chan struct{}
	epoch uint64
	c     *dotConn
	err   error
}

// dotResult is a message of an attempt to its Forward: the query was sent
// (sent), or the attempt ended.
type dotResult struct {
	k, idx int
	resp   []byte
	err    error
	sent   bool
}

// NewDoTForwarder returns a forwarder; it starts no goroutine and opens no
// connection until the first query.
func NewDoTForwarder(o DoTOptions) *DoTForwarder {
	f := &DoTForwarder{
		dialer: o.Dialer, roots: o.Roots,
		connectTimeout: o.ConnectTimeout, queryTimeout: o.QueryTimeout, idleTimeout: o.IdleTimeout,
		forwardTimeout: o.ForwardTimeout, stagger: o.Stagger, holdDown: o.HoldDown,
		onDialError: o.OnDialError, onState: o.OnState, log: o.Logger, clock: o.clock,
		state: DoTOff,
	}
	if f.roots == nil {
		f.roots = SystemRoots
	}
	f.connectTimeout = orDefault(f.connectTimeout, DefaultDoTConnectTimeout)
	f.queryTimeout = orDefault(f.queryTimeout, DefaultDoTQueryTimeout)
	f.idleTimeout = orDefault(f.idleTimeout, DefaultDoTIdleTimeout)
	f.forwardTimeout = orDefault(f.forwardTimeout, DefaultDoTForwardTimeout)
	f.stagger = orDefault(f.stagger, DefaultDoTStagger)
	f.holdDown = orDefault(f.holdDown, DefaultDoTHoldDown)
	if f.log == nil {
		f.log = slog.New(slog.DiscardHandler)
	}
	if f.clock == nil {
		f.clock = realClock{}
	}
	f.life, f.cancelLife = context.WithCancelCause(context.Background())
	if o.Server != nil {
		f.srv = newDotServer(o.Server)
		f.state = DoTIdle
	}
	return f
}

func orDefault(d, def time.Duration) time.Duration {
	if d <= 0 {
		return def
	}
	return d
}

func newDotServer(s *DoTServer) *dotServer {
	n := min(len(s.Addrs), MaxDoTAddrs)
	d := &dotServer{
		cfg:   DoTServer{Name: s.Name, Addrs: slices.Clone(s.Addrs[:n])},
		conns: make([]*dotConn, n),
		dials: make([]*dotDial, n),
	}
	for _, a := range d.cfg.Addrs {
		d.addrs = append(d.addrs, netip.AddrPortFrom(a.Unmap(), DoTPort))
	}
	return d
}

// newEpochLocked ends the epoch: the dials in progress are cut off and
// their result discarded.
func (f *DoTForwarder) newEpochLocked() {
	f.epoch++
	f.cancelLife(errReset)
	if !f.closed {
		f.life, f.cancelLife = context.WithCancelCause(context.Background())
	}
}

// SetServer replaces the resolver (nil turns DoT off). A different
// resolver closes the open connections and cuts off the dials; the
// queries in flight continue with the new resolver (or end, with an
// error on which the Selector does not fall back). The same one changes
// nothing.
func (f *DoTForwarder) SetServer(s *DoTServer) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	var cur *DoTServer
	if f.srv != nil {
		cur = &f.srv.cfg
	}
	if cur.equal(s) {
		return
	}
	f.newEpochLocked()
	if f.srv != nil {
		f.closeAllLocked()
	}
	f.srv = nil
	if s != nil {
		f.srv = newDotServer(s)
		f.setStateLocked(DoTIdle, "")
	} else {
		f.setStateLocked(DoTOff, "")
	}
}

// Reset closes the open connections, cuts off the dials and ends the
// hold-down window. Called when the underlying network changes, so that
// no query of the new network uses a connection of the previous one. A
// query using a closed connection is sent again on a new one.
func (f *DoTForwarder) Reset() {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	f.newEpochLocked()
	if f.srv == nil {
		return
	}
	f.closeAllLocked()
	f.srv.holdUntil = time.Time{}
	f.srv.pendingFail = false
	if f.state == DoTOK {
		f.setStateLocked(DoTIdle, "")
	}
}

// Close closes every connection and waits for the goroutines of the
// forwarder. Later queries fail.
func (f *DoTForwarder) Close() {
	f.mu.Lock()
	if !f.closed {
		f.closed = true
		f.newEpochLocked()
		if f.srv != nil {
			f.closeAllLocked()
		}
	}
	f.mu.Unlock()
	f.wg.Wait()
}

// closeAllLocked closes the connections of the current resolver.
func (f *DoTForwarder) closeAllLocked() {
	for i, c := range f.srv.conns {
		if c != nil {
			c.shutdown(errReset)
			f.srv.conns[i] = nil
		}
	}
}

// State returns the state (Stats.dotState).
func (f *DoTForwarder) State() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.state
}

// Queries returns the queries forwarded over DoT (Stats.dotQueries); the
// queries refused in the hold-down window are not counted.
func (f *DoTForwarder) Queries() int64 { return f.queries.Load() }

// Failures returns the queries that failed on every address
// (Stats.dotFailures).
func (f *DoTForwarder) Failures() int64 { return f.failures.Load() }

// Handshakes returns the TLS handshakes completed (Stats.dotHandshakes).
func (f *DoTForwarder) Handshakes() int64 { return f.handshakes.Load() }

// setStateLocked records a state and reports a change.
func (f *DoTForwarder) setStateLocked(state, class string) {
	if state == f.state && class == f.errClass {
		return
	}
	f.state, f.errClass = state, class
	if state == DoTFailing {
		f.log.Warn("dns upstream failing", "err", class)
	} else {
		f.log.Info("dns upstream state", "state", state)
	}
	if f.onState != nil {
		f.onState(state, class)
	}
}

// Forward sends query (a complete DNS message from the app) to the
// resolver and returns its response with the ID of query, within
// ForwardTimeout. An address that answers SERVFAIL, NOTIMP or REFUSED is
// followed by one more address, and if that answers so too the last
// answer is returned (it is an answer of the resolver, not a failure of
// DoT). An error means that no address answered (a failure, which opens
// the hold-down window), that the query was refused in the window
// (errHoldDown), that the resolver changed (errSuperseded) or that ctx is
// done; only the first is counted as a failure.
func (f *DoTForwarder) Forward(ctx context.Context, query []byte) ([]byte, error) {
	f.mu.Lock()
	srv := f.srv
	if srv == nil {
		f.mu.Unlock()
		return nil, errDoTOff
	}
	probe, err := f.admitLocked(srv)
	f.mu.Unlock()
	if err != nil {
		return nil, err
	}
	if probe {
		defer f.endProbe(srv)
	}
	f.queries.Add(1)
	if f.roots().Len() == 0 {
		// Nothing to verify against: fail without opening a socket.
		err := &DoTError{Class: ErrClassTLSVerify, Err: errNoRoots}
		f.failed(srv, err)
		return nil, err
	}
	fctx, cancel := context.WithCancelCause(ctx)
	defer cancel(nil)
	t := f.clock.AfterFunc(f.forwardTimeout, func() { cancel(errForwardTimeout) })
	defer t.Stop()
	for {
		resp, err := f.forwardTo(fctx, srv, query)
		if err == nil {
			return resp, nil
		}
		if ctx.Err() != nil {
			return nil, fmt.Errorf("dot forward: %w", context.Cause(ctx))
		}
		f.mu.Lock()
		cur, closed := f.srv, f.closed
		f.mu.Unlock()
		if cur == srv && !closed {
			if !errors.Is(err, errForwardTimeout) || !f.deferFailure(srv) {
				f.failed(srv, err)
			}
			return nil, fmt.Errorf("dot forward: %w", err)
		}
		if closed || cur == nil || fctx.Err() != nil {
			return nil, fmt.Errorf("dot forward: %w", errSuperseded)
		}
		// Another resolver: the query goes to it, within the same time.
		srv = cur
	}
}

// admitLocked decides whether a query may try srv: always outside the
// hold-down window; inside it never; after it, one query at a time (the
// probe, true).
func (f *DoTForwarder) admitLocked(srv *dotServer) (probe bool, err error) {
	if srv.holdUntil.IsZero() {
		return false, nil
	}
	if srv.probing || f.clock.Now().Before(srv.holdUntil) {
		return false, &DoTError{Class: srv.holdClass, Err: errHoldDown}
	}
	srv.probing = true
	return true, nil
}

func (f *DoTForwarder) endProbe(srv *dotServer) {
	f.mu.Lock()
	srv.probing = false
	f.mu.Unlock()
}

// forwardTo sends query to the addresses of srv, from the preferred one.
// The next address starts when an attempt fails or gets SERVFAIL, NOTIMP
// or REFUSED, or when no attempt has sent the query after Stagger (the
// previous addresses are still connecting); the first final answer wins
// and the other attempts are cancelled. It returns when ctx is done at
// the latest, after the attempts have ended.
func (f *DoTForwarder) forwardTo(ctx context.Context, srv *dotServer, query []byte) ([]byte, error) {
	n := len(srv.addrs)
	f.mu.Lock()
	start := srv.preferred
	f.mu.Unlock()

	actx, cancel := context.WithCancel(ctx)
	var wg sync.WaitGroup
	defer func() {
		cancel()
		wg.Wait()
	}()
	// Each attempt sends at most two messages: never blocks.
	results := make(chan dotResult, 2*n)
	sent := make([]bool, n)
	running := make([]bool, n)
	launched, pending := 0, 0
	launch := func() {
		k := launched
		launched++
		pending++
		running[k] = true
		wg.Add(1)
		go f.tryAddr(actx, srv, (start+k)%n, k, query, results, &wg)
	}
	// The stagger timer of the newest attempt; an older one that fired
	// late is recognised by its generation. It is armed before the attempt
	// is launched, so it exists as soon as the attempt can be observed
	// (a connection accepted by the server).
	staggered := make(chan int, n+1)
	var st stopper
	gen := 0
	arm := func() {
		if st != nil {
			st.Stop()
			st = nil
		}
		if launched+1 < n {
			gen++
			g := gen
			st = f.clock.AfterFunc(f.stagger, func() { staggered <- g })
		}
	}
	defer func() {
		if st != nil {
			st.Stop()
		}
	}()
	anySent := func() bool {
		for k := range launched {
			if running[k] && sent[k] {
				return true
			}
		}
		return false
	}

	arm()
	launch()
	var lastErr error
	var lastAnswer []byte
	answers := 0
loop:
	for {
		select {
		case r := <-results:
			if r.sent {
				sent[r.k] = true
				continue
			}
			running[r.k] = false
			pending--
			switch {
			case r.err != nil:
				if errors.Is(r.err, errSuperseded) {
					return nil, r.err
				}
				if ctx.Err() == nil {
					f.log.Debug("dot attempt failed", "addr", srv.addrs[r.idx], "err", r.err)
					lastErr = r.err
				}
			case retryableRcode(r.resp):
				lastAnswer = r.resp
				if answers++; answers >= maxRcodeAddrs {
					break loop
				}
			default:
				f.answered(srv, r.idx, true)
				return r.resp, nil
			}
			if ctx.Err() == nil && launched < n {
				arm()
				launch()
				continue
			}
			if pending == 0 {
				break loop
			}
		case g := <-staggered:
			if g == gen && launched < n && !anySent() {
				arm()
				launch()
			}
		case <-ctx.Done():
			break loop
		}
	}
	if lastAnswer != nil {
		f.answered(srv, 0, false)
		return lastAnswer, nil
	}
	if lastErr == nil {
		lastErr = &DoTError{Class: ErrClassTimeout, Err: context.Cause(ctx)}
	}
	return nil, fmt.Errorf("all %d addresses failed: %w", n, lastErr)
}

// tryAddr is an attempt on the address idx of srv (the k-th of its
// Forward): the query is sent once more on a new connection if the
// connection closed under it (errReset).
func (f *DoTForwarder) tryAddr(ctx context.Context, srv *dotServer, idx, k int, query []byte, results chan<- dotResult, wg *sync.WaitGroup) {
	defer wg.Done()
	var resp []byte
	var err error
	defer func() {
		if p := recover(); p != nil {
			f.log.Error("recovered panic in dot attempt")
			resp, err = nil, &DoTError{Class: ErrClassOther, Err: errPanic}
		}
		results <- dotResult{k: k, idx: idx, resp: resp, err: err}
	}()
	notified := false
	onSent := func() {
		if !notified {
			notified = true
			results <- dotResult{k: k, idx: idx, sent: true}
		}
	}
	for resets := 0; ; resets++ {
		resp, err = f.attempt(ctx, srv, idx, query, onSent)
		if err == nil || resets > 0 || ctx.Err() != nil ||
			!errors.Is(err, errReset) || errors.Is(err, errSuperseded) {
			return
		}
	}
}

// attempt sends query to the address idx of srv and waits for the
// response; onSent is called before the query is written.
func (f *DoTForwarder) attempt(ctx context.Context, srv *dotServer, idx int, query []byte, onSent func()) ([]byte, error) {
	c, err := f.conn(ctx, srv, idx)
	if err != nil {
		return nil, err
	}
	defer c.release()
	onSent()
	return c.exchange(ctx, query)
}

// answered records an answer of the resolver and ends the hold-down
// window. With prefer, the address idx gave a final answer: it becomes
// the preferred one, and the connections to the other addresses close
// when their queries end. A query that outlived its resolver (SetServer)
// changes nothing.
func (f *DoTForwarder) answered(srv *dotServer, idx int, prefer bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.srv != srv {
		return
	}
	srv.holdUntil = time.Time{}
	srv.pendingFail = false
	if prefer && srv.preferred != idx {
		srv.preferred = idx
		for j, c := range srv.conns {
			if j != idx && c != nil {
				c.retire()
				srv.conns[j] = nil
			}
		}
	}
	f.setStateLocked(DoTOK, "")
}

// failed records a query that failed on every address of srv and opens
// the hold-down window. A query that outlived its resolver (SetServer,
// Close) is not a failure of the current one.
func (f *DoTForwarder) failed(srv *dotServer, err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.srv != srv || f.closed {
		return
	}
	f.failLocked(srv, errClass(err))
}

// errClass returns the class of a DoT error (other if it has none).
func errClass(err error) string {
	var de *DoTError
	if errors.As(err, &de) {
		return de.Class
	}
	return ErrClassOther
}

func (f *DoTForwarder) failLocked(srv *dotServer, class string) {
	srv.pendingFail = false
	f.failures.Add(1)
	srv.holdUntil = f.clock.Now().Add(f.holdDown)
	srv.holdClass = class
	f.setStateLocked(DoTFailing, class)
}

// deferFailure leaves to the dials in progress for srv the outcome of a
// query that ran out of ForwardTimeout before any address failed: the
// handshake may take longer on a slow network (ConnectTimeout is longer
// than ForwardTimeout). A successful dial then means no failure; the
// failure of the last dial is counted as the failure of the query. It
// returns false if no dial is in progress.
func (f *DoTForwarder) deferFailure(srv *dotServer) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.srv != srv || f.closed {
		return true // superseded: not a failure of the current resolver
	}
	if !dialing(srv) {
		return false
	}
	srv.pendingFail = true
	return true
}

func dialing(srv *dotServer) bool {
	return slices.ContainsFunc(srv.dials, func(d *dotDial) bool { return d != nil })
}

// forget removes a closed connection; with no connection left an ok
// state becomes idle.
func (f *DoTForwarder) forget(c *dotConn) {
	f.mu.Lock()
	defer f.mu.Unlock()
	srv := c.srv
	if f.srv != srv || f.closed {
		return // no state change while stopping
	}
	if srv.conns[c.idx] == c {
		srv.conns[c.idx] = nil
	}
	if f.state == DoTOK && !slices.ContainsFunc(srv.conns, func(c *dotConn) bool { return c != nil }) {
		f.setStateLocked(DoTIdle, "")
	}
}

// conn returns an open connection to the address idx of srv, acquired for
// one query (the caller releases it), waiting for a dial if needed.
// Concurrent queries for the same address share one dial, which does not
// depend on the context of any of them; a dial cut off by Reset is
// followed by a new one. errSuperseded: srv is no longer the resolver.
func (f *DoTForwarder) conn(ctx context.Context, srv *dotServer, idx int) (*dotConn, error) {
	for {
		f.mu.Lock()
		if f.closed || f.srv != srv {
			f.mu.Unlock()
			return nil, errSuperseded
		}
		if c := srv.conns[idx]; c != nil {
			if c.acquire() {
				f.mu.Unlock()
				return c, nil
			}
			srv.conns[idx] = nil
		}
		d := srv.dials[idx]
		if d == nil {
			d = f.startDialLocked(srv, idx)
		}
		f.mu.Unlock()

		select {
		case <-d.done:
		case <-ctx.Done():
			return nil, context.Cause(ctx)
		}
		if d.err == nil {
			if d.c.acquire() {
				return d.c, nil
			}
			// Closed at once (by the server, or retired): one more
			// connection is tried by tryAddr.
			return nil, &DoTError{Class: ErrClassOther, Err: errReset}
		}
		f.mu.Lock()
		stale := d.epoch != f.epoch
		f.mu.Unlock()
		if !stale {
			return nil, d.err
		}
	}
}

// startDialLocked starts the dial of the address idx of srv in a
// goroutine, in the current epoch.
func (f *DoTForwarder) startDialLocked(srv *dotServer, idx int) *dotDial {
	d := &dotDial{done: make(chan struct{}), epoch: f.epoch}
	srv.dials[idx] = d
	if srv.tls == nil {
		srv.tls = f.tlsConfig(srv.cfg.Name)
	}
	f.wg.Add(1)
	go f.runDial(f.life, srv, idx, d, srv.tls)
	return d
}

// runDial opens the connection of d and publishes it.
func (f *DoTForwarder) runDial(life context.Context, srv *dotServer, idx int, d *dotDial, cfg *tls.Config) {
	defer f.wg.Done()
	var c *dotConn
	var err error
	defer func() {
		if p := recover(); p != nil {
			f.log.Error("recovered panic in dot dial")
			c, err = nil, &DoTError{Class: ErrClassOther, Err: errPanic}
		}
		f.finishDial(srv, idx, d, c, err)
	}()
	c, err = f.dial(life, srv, idx, cfg)
}

// finishDial installs the connection of a dial of the current epoch and
// wakes up the queries waiting for it.
func (f *DoTForwarder) finishDial(srv *dotServer, idx int, d *dotDial, c *dotConn, err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if srv.dials[idx] == d {
		srv.dials[idx] = nil
	}
	current := !f.closed && f.srv == srv && f.epoch == d.epoch
	if err == nil && !current {
		c.shutdown(errReset)
		c, err = nil, &DoTError{Class: ErrClassOther, Err: errReset}
	}
	switch {
	case err == nil:
		if old := srv.conns[idx]; old != nil {
			old.retire()
		}
		srv.conns[idx] = c
		f.wg.Add(1)
		go c.readLoop()
		c.armIdle() // closed after IdleTimeout if no query takes it
		// The resolver is reachable and its certificate verified: no
		// hold-down window, no failing state (a slow handshake may have
		// outlived the query that started it).
		srv.pendingFail = false
		srv.holdUntil = time.Time{}
		if f.state == DoTFailing {
			f.setStateLocked(DoTOK, "")
		}
	case current && srv.pendingFail && !dialing(srv):
		f.failLocked(srv, errClass(err))
	}
	d.c, d.err = c, err
	close(d.done)
}

// tlsConfig returns the TLS configuration for the resolver name: verified
// against the trust anchors, TLS 1.2 at least, no session cache (every
// handshake is a full one, ADR-079).
func (f *DoTForwarder) tlsConfig(name string) *tls.Config {
	return &tls.Config{
		ServerName: name,
		RootCAs:    f.roots().pool,
		MinVersion: tls.VersionTLS12,
	}
}

// dial opens a protected TCP connection to the address idx of srv and
// runs the TLS handshake, within ConnectTimeout; life cuts it off.
func (f *DoTForwarder) dial(life context.Context, srv *dotServer, idx int, cfg *tls.Config) (*dotConn, error) {
	dst := srv.addrs[idx]
	dctx, cancel := context.WithCancelCause(life)
	defer cancel(nil)
	t := f.clock.AfterFunc(f.connectTimeout, func() { cancel(errConnectTimeout) })
	defer t.Stop()
	raw, err := f.dialer.DialTCP(dctx, dst)
	if err != nil {
		if f.onDialError != nil && life.Err() == nil {
			f.onDialError(dst, err)
		}
		f.log.Debug("dot dial failed", "addr", dst, "err", err)
		return nil, &DoTError{Class: dialClass(dctx, err), Err: err}
	}
	tc := tls.Client(raw, cfg)
	if err := tc.HandshakeContext(dctx); err != nil {
		_ = raw.Close()
		f.log.Debug("dot handshake failed", "addr", dst, "err", err)
		return nil, &DoTError{Class: handshakeClass(dctx, err), Err: err}
	}
	f.handshakes.Add(1)
	f.log.Debug("dot connected", "addr", dst)
	return newDotConn(f, srv, idx, raw, tc), nil
}

// dialClass classifies a failed dial (the classes of Stats.dialErrorsBy,
// plus protect).
func dialClass(ctx context.Context, err error) string {
	switch {
	case errors.Is(err, upstream.ErrProtect):
		return ErrClassProtect
	case errors.Is(context.Cause(ctx), errConnectTimeout),
		errors.Is(err, syscall.ETIMEDOUT),
		errors.Is(err, os.ErrDeadlineExceeded),
		errors.Is(err, context.DeadlineExceeded):
		return ErrClassTimeout
	case errors.Is(err, syscall.ECONNREFUSED):
		return ErrClassRefused
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		return ErrClassUnreachable
	case errors.Is(err, syscall.EPERM), errors.Is(err, syscall.EACCES):
		return ErrClassPermission
	}
	return ErrClassOther
}

// handshakeClass classifies a failed TLS handshake: a certificate that
// does not verify (unknown authority, wrong name, expired) is tls_verify.
func handshakeClass(ctx context.Context, err error) string {
	var verr *tls.CertificateVerificationError
	var unknown x509.UnknownAuthorityError
	var host x509.HostnameError
	var invalid x509.CertificateInvalidError
	switch {
	case errors.As(err, &verr), errors.As(err, &unknown), errors.As(err, &host), errors.As(err, &invalid):
		return ErrClassTLSVerify
	case errors.Is(context.Cause(ctx), errConnectTimeout), errors.Is(err, os.ErrDeadlineExceeded):
		return ErrClassTimeout
	}
	return ErrClassTLSHandshake
}
