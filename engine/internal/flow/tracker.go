// SPDX-License-Identifier: GPL-3.0-or-later

// Package flow tracks the forwarded flows (TCP connections and UDP
// associations) and turns them into flow_open, flow_update and flow_close
// events (docs/ENGINE_API.md, ADR-040, ADR-041).
//
// The forwarder calls the hooks of a Record: AddUp/AddDown on every copied
// chunk (one atomic add, plus one atomic load in the common case), the
// metadata setters when a name or TLS details are found, and Close with
// the cause. A single timer goroutine (updates.go) emits the flow_update
// events, and sleeps while no flow is dirty.
package flow

import (
	"log/slog"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

// Emitter receives the flow events. Emit must never block: it runs on the
// forwarding goroutines, sometimes under the tracker lock (it may drop the
// event, see the engine batcher). It must not call back into the Tracker.
type Emitter interface {
	Emit(ev *Event)
}

// DefaultUpdateInterval is the default period of flow_update events
// (flowUpdateIntervalMs).
const DefaultUpdateInterval = 5 * time.Second

// Tracker allocates the flow ids of one engine run and owns the record
// of every open flow. A nil *Tracker disables tracking: Open returns a nil
// *Record, whose methods are no-ops.
type Tracker struct {
	emit Emitter
	log  *slog.Logger
	now  func() time.Time
	geo  func(netip.Addr) *Geo

	interval atomic.Int64 // time.Duration of the update period
	nextID   atomic.Uint32

	opened     atomic.Int64
	uidUnknown atomic.Int64
	// wakeups counts the expirations of the update timer (tests: no timer
	// fires while no flow is dirty).
	wakeups atomic.Int64

	mu     sync.Mutex
	active map[uint32]*Record
	dirty  []*Record
	closed bool

	kick chan struct{}
	stop chan struct{}
	done chan struct{}
}

// Options configure a Tracker. Zero values take the defaults.
type Options struct {
	// UpdateInterval is the flow_update period (DefaultUpdateInterval).
	UpdateInterval time.Duration
	// Logger is used for diagnostics (discarded if nil).
	Logger *slog.Logger
	// Now returns the wall clock used for the event timestamps (time.Now).
	Now func() time.Time
	// Geo locates the destination of a flow that has no Meta.Geo when it
	// opens (P6, ADR-043); nil or a nil result: no geo in flow_open. It is
	// called once per flow, outside the tracker lock, and must not block.
	Geo func(netip.Addr) *Geo
}

// NewTracker returns a tracker emitting to emit and starts its update
// goroutine; Close stops it.
func NewTracker(emit Emitter, opts Options) *Tracker {
	if opts.UpdateInterval <= 0 {
		opts.UpdateInterval = DefaultUpdateInterval
	}
	if opts.Logger == nil {
		opts.Logger = slog.New(slog.DiscardHandler)
	}
	if opts.Now == nil {
		opts.Now = time.Now
	}
	t := &Tracker{
		emit:   emit,
		log:    opts.Logger,
		now:    opts.Now,
		geo:    opts.Geo,
		active: make(map[uint32]*Record),
		kick:   make(chan struct{}, 1),
		stop:   make(chan struct{}),
		done:   make(chan struct{}),
	}
	t.interval.Store(int64(opts.UpdateInterval))
	go t.runUpdates()
	return t
}

// Open describes a new flow.
type Open struct {
	Proto uint8
	Src   netip.AddrPort // app side, as seen on the TUN
	Dst   netip.AddrPort // original destination
	UID   int32
	// Start is when the first packet of the flow arrived (SYN or first
	// datagram); it is the ts of flow_open.
	Start time.Time
	// Meta is the metadata known at open (domain from the DNS cache, geo).
	Meta Meta
}

// Now returns the tracker clock (the wall clock unless a test replaced it).
func (t *Tracker) Now() time.Time {
	if t == nil {
		return time.Now()
	}
	return t.now()
}

// Open registers a flow whose upstream is connected and emits flow_open.
// It returns nil if the tracker is nil or closed (the forwarder then runs
// untracked).
func (t *Tracker) Open(o Open) *Record {
	if t == nil {
		return nil
	}
	t.locate(&o)
	r := t.newRecord(o)
	// flow_open is emitted under t.mu (Emit never blocks): a concurrent
	// Close cannot emit flow_close(stop) for r before it.
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return nil
	}
	t.active[r.ID] = r
	t.emitOpen(r)
	return r
}

// Failed reports a flow that never opened (the upstream dial failed or was
// cancelled): flow_open followed by flow_close with reason and err.
func (t *Tracker) Failed(o Open, reason Reason, err string) {
	if t == nil {
		return
	}
	t.locate(&o)
	// Under t.mu, like Open: no event of the flow follows Close.
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return
	}
	r := t.newRecord(o)
	t.emitOpen(r)
	r.closed = true
	t.emit.Emit(&Event{Kind: KindClose, ID: r.ID, Ts: t.now().UnixMilli(), Reason: reason, Err: err})
}

// locate sets the geo of a flow about to open, outside the tracker lock.
func (t *Tracker) locate(o *Open) {
	if o.Meta.Geo == nil && t.geo != nil {
		o.Meta.Geo = t.geo(o.Dst.Addr())
	}
}

func (t *Tracker) newRecord(o Open) *Record {
	r := &Record{
		t:     t,
		ID:    t.nextID.Add(1),
		Proto: o.Proto,
		Src:   o.Src,
		Dst:   o.Dst,
		UID:   o.UID,
		Start: o.Start,
		meta:  o.Meta,
	}
	if r.Start.IsZero() {
		r.Start = t.now()
	}
	t.opened.Add(1)
	if r.UID < 0 {
		t.uidUnknown.Add(1)
	}
	return r
}

func (t *Tracker) emitOpen(r *Record) {
	t.emit.Emit(&Event{
		Kind: KindOpen, ID: r.ID, Ts: r.Start.UnixMilli(),
		Proto: r.Proto, Src: r.Src, Dst: r.Dst, UID: r.UID, Meta: r.meta,
	})
}

// close implements Record.Close. The record lock orders flow_close after
// any flow_update of the same flow.
func (t *Tracker) close(r *Record, reason Reason, err string) bool {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return false
	}
	r.closed = true
	if reason != ReasonDialFailed {
		err = ""
	}
	t.emit.Emit(&Event{
		Kind: KindClose, ID: r.ID, Ts: t.now().UnixMilli(),
		Up: r.up.Load(), Down: r.down.Load(), Reason: reason, Err: err,
	})
	r.mu.Unlock()
	t.mu.Lock()
	delete(t.active, r.ID)
	t.mu.Unlock()
	return true
}

// SetUpdateInterval changes the flow_update period; it applies from the
// next period.
func (t *Tracker) SetUpdateInterval(d time.Duration) {
	if t == nil || d <= 0 {
		return
	}
	t.interval.Store(int64(d))
}

// Close emits flow_close(reason) for every flow still open, stops the
// update goroutine and waits for it. Later Open calls return nil. It is
// idempotent.
func (t *Tracker) Close(reason Reason) {
	if t == nil {
		return
	}
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		<-t.done
		return
	}
	t.closed = true
	open := make([]*Record, 0, len(t.active))
	for _, r := range t.active {
		open = append(open, r)
	}
	t.mu.Unlock()
	for _, r := range open {
		r.Close(reason, "")
	}
	close(t.stop)
	<-t.done
	if len(open) > 0 {
		t.log.Debug("flows closed by the tracker", "n", len(open), "reason", string(reason))
	}
}

// Active returns the number of open flows.
func (t *Tracker) Active() int {
	if t == nil {
		return 0
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.active)
}

// Opened returns the number of flows reported with flow_open (failed dials
// included): Stats.flowsOpened.
func (t *Tracker) Opened() int64 {
	if t == nil {
		return 0
	}
	return t.opened.Load()
}

// UIDUnknown returns the number of flows with UID -1: Stats.uidUnknown.
func (t *Tracker) UIDUnknown() int64 {
	if t == nil {
		return 0
	}
	return t.uidUnknown.Load()
}

// Wakeups returns how many times the update timer fired (tests).
func (t *Tracker) Wakeups() int64 {
	if t == nil {
		return 0
	}
	return t.wakeups.Load()
}
