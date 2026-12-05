// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"log/slog"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// EventSink receives batched events as a JSON array (mobile.EventSink).
// Since api.2 OnEvents may block (backpressure, ADR-040): the batcher calls
// it from a single goroutine, never from the packet path. The payload is
// not reused after the call returns.
type EventSink interface {
	OnEvents(payload []byte)
}

// Error codes of the engine_error event (docs/ENGINE_API.md).
const (
	CodeTunRead  = "tun_read"
	CodeTunWrite = "tun_write"
	CodePanic    = "panic"
	CodeProtect  = "protect"
	CodeStack    = "stack"
)

// Limits of the event queue (docs/ENGINE_API.md, "Eventi"; ADR-040).
const (
	// MaxPendingEvents bounds the events waiting for the sink; updates of
	// the same flow are merged and take one slot. Beyond it new events are
	// dropped and counted.
	MaxPendingEvents = 8192
	// MaxEventsPerPayload bounds one OnEvents call (about 250 KB).
	MaxEventsPerPayload = 1000
)

// queued is an event waiting for delivery: a flow event, or a pre-encoded
// JSON object (engine_error).
type queued struct {
	flow flow.Event
	raw  []byte
}

func (q *queued) appendJSON(b []byte) []byte {
	if q.raw != nil {
		return append(b, q.raw...)
	}
	return q.flow.AppendJSON(b)
}

// batcher queues the events and delivers them to the sink at most once per
// interval, in payloads of at most MaxEventsPerPayload events, from a
// single goroutine. It has no ticker: the goroutine sleeps until the first
// event of a batch arrives. Enqueuing never blocks: when the sink is slow
// the queue grows up to MaxPendingEvents, then events are dropped (ADR-040;
// fatal errors, events_dropped and catch-up payloads: ADR-065).
type batcher struct {
	sink     EventSink
	interval time.Duration
	log      *slog.Logger
	now      func() time.Time
	limit    int // MaxPendingEvents; smaller in tests

	mu      sync.Mutex
	queue   []*queued
	updates map[uint32]*queued // pending flow_update by flow id, for merging
	// upstream is the newest dns_upstream event still queued.
	upstream *queued
	dropped  int64 // since the last events_dropped
	closed   bool

	totalDropped atomic.Int64
	// delivered counts the payloads handed to the sink (tests).
	delivered atomic.Int64
	// wakeups counts the expirations of the batch timer (tests: it never
	// fires while nothing is queued, ADR-065 point 6).
	wakeups atomic.Int64

	kick     chan struct{} // the queue became non-empty
	urgent   chan struct{} // deliver now (fatal errors)
	stop     chan struct{}
	stopOnce sync.Once
	done     chan struct{}
}

func newBatcher(sink EventSink, interval time.Duration, log *slog.Logger) *batcher {
	b := &batcher{
		sink:     sink,
		interval: interval,
		log:      log,
		now:      time.Now,
		limit:    MaxPendingEvents,
		updates:  make(map[uint32]*queued),
		kick:     make(chan struct{}, 1),
		urgent:   make(chan struct{}, 1),
		stop:     make(chan struct{}),
		done:     make(chan struct{}),
	}
	go b.run()
	return b
}

// Emit implements flow.Emitter. It never blocks.
func (b *batcher) Emit(ev *flow.Event) {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	switch ev.Kind {
	case flow.KindUpdate:
		if q := b.updates[ev.ID]; q != nil {
			q.flow.Merge(ev)
			b.mu.Unlock()
			return
		}
	case flow.KindClose:
		// A later update of this id (there is none) must not merge into
		// one queued before the close.
		delete(b.updates, ev.ID)
	}
	if len(b.queue) >= b.limit {
		b.dropLocked()
		return
	}
	q := &queued{flow: *ev}
	if ev.Kind == flow.KindUpdate {
		b.updates[ev.ID] = q
	}
	b.pushLocked(q)
}

// errorEvent is the engine_error event. Msg never contains addresses,
// domain names or app names.
func errorEventJSON(ts int64, code string, fatal bool, msg string) []byte {
	b := make([]byte, 0, 96+len(msg))
	b = append(b, `{"t":"engine_error","ts":`...)
	b = strconv.AppendInt(b, ts, 10)
	b = append(b, `,"code":`...)
	b = flow.AppendJSONString(b, code)
	b = append(b, `,"fatal":`...)
	b = strconv.AppendBool(b, fatal)
	b = append(b, `,"msg":`...)
	b = flow.AppendJSONString(b, msg)
	return append(b, '}')
}

// dnsUpstreamEventJSON is the dns_upstream event (ADR-051): the new state
// of the DoT upstream and, when failing, the error class. Never an
// address or a name.
func dnsUpstreamEventJSON(ts int64, state, errClass string) []byte {
	b := make([]byte, 0, 80)
	b = append(b, `{"t":"dns_upstream","ts":`...)
	b = strconv.AppendInt(b, ts, 10)
	b = append(b, `,"state":`...)
	b = flow.AppendJSONString(b, state)
	if errClass != "" {
		b = append(b, `,"err":`...)
		b = flow.AppendJSONString(b, errClass)
	}
	return append(b, '}')
}

// emitDNSUpstream queues a dns_upstream event. It never blocks: the DoT
// forwarder calls it with its lock held. The event is never dropped, so
// that the app always learns the last state: with the queue full it
// replaces the dns_upstream event still queued, if there is one, or goes
// beyond the limit (by one event at most, like the fatal errors).
func (b *batcher) emitDNSUpstream(state, errClass string) {
	raw := dnsUpstreamEventJSON(b.now().UnixMilli(), state, errClass)
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	if len(b.queue) >= b.limit && b.upstream != nil {
		b.upstream.raw = raw
		b.mu.Unlock()
		return
	}
	q := &queued{raw: raw}
	b.upstream = q
	b.pushLocked(q)
}

// emitDNS queues a dns event (M1-P5b). It never blocks; with the queue full
// the event is dropped and counted, like a flow event.
func (b *batcher) emitDNS(ev *dns.Event) {
	raw := ev.AppendJSON(make([]byte, 0, 256))
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	if len(b.queue) >= b.limit {
		b.dropLocked()
		return
	}
	b.pushLocked(&queued{raw: raw})
}

// emitError queues an engine_error. A fatal error is never dropped and is
// delivered at once.
func (b *batcher) emitError(code string, fatal bool, msg string) {
	q := &queued{raw: errorEventJSON(b.now().UnixMilli(), code, fatal, msg)}
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return
	}
	if !fatal && len(b.queue) >= b.limit {
		b.dropLocked()
		return
	}
	b.pushLocked(q)
	if fatal {
		signal(b.urgent)
	}
}

// pushLocked appends q and unlocks; it wakes the goroutine if the queue was
// empty.
func (b *batcher) pushLocked(q *queued) {
	b.queue = append(b.queue, q)
	first := len(b.queue) == 1
	b.mu.Unlock()
	if first {
		signal(b.kick)
	}
}

// dropLocked counts a dropped event and unlocks.
func (b *batcher) dropLocked() {
	b.dropped++
	b.mu.Unlock()
	b.totalDropped.Add(1)
}

func signal(c chan struct{}) {
	select {
	case c <- struct{}{}:
	default:
	}
}

func (b *batcher) run() {
	defer close(b.done)
	for {
		select {
		case <-b.kick:
		case <-b.urgent:
			b.deliverBacklog()
			continue
		case <-b.stop:
			b.drain()
			return
		}
		t := time.NewTimer(b.interval)
		select {
		case <-t.C:
			b.wakeups.Add(1)
		case <-b.urgent:
			t.Stop()
		case <-b.stop:
			t.Stop()
			b.drain()
			return
		}
		b.deliverBacklog()
	}
}

// deliverBacklog delivers one payload, and more right after it while the
// payloads are full (the sink is catching up with a backlog). Events
// queued during a partial payload wait for the next interval.
func (b *batcher) deliverBacklog() {
	for {
		if b.deliver() < MaxEventsPerPayload {
			return
		}
	}
}

// drain delivers everything, at stop. Events emitted afterwards are
// discarded.
func (b *batcher) drain() {
	for {
		b.mu.Lock()
		if len(b.queue) == 0 && b.dropped == 0 {
			b.closed = true
			b.mu.Unlock()
			return
		}
		b.mu.Unlock()
		b.deliver()
	}
}

// deliver takes up to MaxEventsPerPayload events (an events_dropped first,
// if events were dropped since the last one), encodes them and calls the
// sink, which may block. It returns the number of events delivered.
func (b *batcher) deliver() int {
	b.mu.Lock()
	dropped := b.dropped
	b.dropped = 0
	n := len(b.queue)
	room := MaxEventsPerPayload
	if dropped > 0 {
		room-- // the events_dropped event
	}
	if n > room {
		n = room
	}
	evs := b.queue[:n:n]
	if n == len(b.queue) {
		b.queue = nil
	} else {
		b.queue = b.queue[n:]
	}
	for _, q := range evs {
		if q.raw == nil && q.flow.Kind == flow.KindUpdate && b.updates[q.flow.ID] == q {
			delete(b.updates, q.flow.ID)
		}
		if q == b.upstream {
			b.upstream = nil
		}
	}
	b.mu.Unlock()

	count := n
	if dropped > 0 {
		count++
		b.log.Warn("events dropped", "n", dropped)
	}
	if count == 0 {
		return 0
	}
	buf := make([]byte, 0, 64+n*200)
	buf = append(buf, '[')
	if dropped > 0 {
		buf = append(buf, `{"t":"events_dropped","ts":`...)
		buf = strconv.AppendInt(buf, b.now().UnixMilli(), 10)
		buf = append(buf, `,"n":`...)
		buf = strconv.AppendInt(buf, dropped, 10)
		buf = append(buf, '}')
	}
	for i, q := range evs {
		if i > 0 || dropped > 0 {
			buf = append(buf, ',')
		}
		buf = q.appendJSON(buf)
	}
	buf = append(buf, ']')
	b.call(buf)
	return count
}

func (b *batcher) call(payload []byte) {
	defer func() {
		if r := recover(); r != nil {
			b.log.Error("event sink panicked")
		}
	}()
	b.delivered.Add(1)
	b.sink.OnEvents(payload)
}

// droppedTotal returns the events dropped since the start (Stats).
func (b *batcher) droppedTotal() int64 {
	if b == nil {
		return 0
	}
	return b.totalDropped.Load()
}

// pending returns the number of queued events (tests).
func (b *batcher) pending() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return len(b.queue)
}

// close delivers the pending events and stops the goroutine. It blocks
// while the sink blocks.
func (b *batcher) close() {
	b.stopOnce.Do(func() { close(b.stop) })
	<-b.done
}
