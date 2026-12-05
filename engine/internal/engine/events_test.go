// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"encoding/json"
	"log/slog"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// gateSink records every payload; while closed (block) OnEvents waits for
// the gate to open, like an app whose consumer is behind.
type gateSink struct {
	mu       sync.Mutex
	payloads [][]map[string]any
	gate     chan struct{} // nil: never block
	entered  chan struct{} // receives once per call, if not nil
	delay    time.Duration
}

func (s *gateSink) OnEvents(payload []byte) {
	if s.entered != nil {
		select {
		case s.entered <- struct{}{}:
		default:
		}
	}
	if s.gate != nil {
		<-s.gate
	}
	if s.delay > 0 {
		time.Sleep(s.delay)
	}
	var evs []map[string]any
	if err := json.Unmarshal(payload, &evs); err != nil {
		panic("invalid payload: " + err.Error())
	}
	s.mu.Lock()
	s.payloads = append(s.payloads, evs)
	s.mu.Unlock()
}

func (s *gateSink) all() []map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []map[string]any
	for _, p := range s.payloads {
		out = append(out, p...)
	}
	return out
}

func (s *gateSink) sizes() []int {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []int
	for _, p := range s.payloads {
		out = append(out, len(p))
	}
	return out
}

func quietLog() *slog.Logger { return slog.New(slog.DiscardHandler) }

func update(id uint32, up int64) *flow.Event {
	return &flow.Event{Kind: flow.KindUpdate, ID: id, Ts: 1, Up: up}
}

func TestBatcherMergesUpdatesOfAFlow(t *testing.T) {
	s := &gateSink{}
	b := newBatcher(s, time.Hour, quietLog())
	b.Emit(&flow.Event{Kind: flow.KindOpen, ID: 1, Ts: 1})
	b.Emit(&flow.Event{Kind: flow.KindUpdate, ID: 1, Ts: 2, Up: 10, Meta: flow.Meta{Domain: "a.example", DomainSrc: flow.DomainSNI}})
	b.Emit(update(2, 1))
	b.Emit(update(1, 20))
	b.Emit(update(1, 30))
	b.Emit(&flow.Event{Kind: flow.KindClose, ID: 1, Ts: 3, Up: 31, Reason: flow.ReasonFIN})
	if got := b.pending(); got != 4 {
		t.Errorf("pending = %d, want 4 (open, merged update, update of 2, close)", got)
	}
	b.close()
	evs := s.all()
	if len(evs) != 4 {
		t.Fatalf("events = %v", evs)
	}
	u := evs[1]
	if u["t"] != "flow_update" || u["up"] != 30.0 || u["domain"] != "a.example" {
		t.Errorf("merged update = %v, want up 30 with the domain of the first", u)
	}
	if evs[3]["t"] != "flow_close" || evs[3]["up"] != 31.0 {
		t.Errorf("last event = %v", evs[3])
	}
}

// TestBatcherBackpressure: with the sink blocked, Emit never blocks; the
// queue holds MaxPendingEvents, the rest is dropped and reported first in
// the next payload; every payload has at most MaxEventsPerPayload events.
func TestBatcherBackpressure(t *testing.T) {
	s := &gateSink{gate: make(chan struct{}), entered: make(chan struct{}, 1)}
	b := newBatcher(s, 10*time.Millisecond, quietLog())
	b.Emit(update(0, 1))
	<-s.entered // the goroutine is now blocked in OnEvents with one event

	const extra = 100
	start := time.Now()
	for i := range MaxPendingEvents + extra {
		b.Emit(update(uint32(i+1), 1)) // distinct ids: nothing merges
	}
	// Updates of queued flows still merge when the queue is full.
	b.Emit(update(1, 99))
	if d := time.Since(start); d > time.Second {
		t.Errorf("Emit took %v with a blocked sink", d)
	}
	if got := b.droppedTotal(); got != extra {
		t.Errorf("dropped = %d, want %d", got, extra)
	}
	b.emitError(CodeTunRead, true, "fatal is never dropped")

	close(s.gate)
	b.close()
	sizes := s.sizes()
	total := 0
	for _, n := range sizes {
		if n > MaxEventsPerPayload {
			t.Errorf("payload of %d events", n)
		}
		total += n
	}
	// 1 + MaxPendingEvents updates + events_dropped + the fatal error.
	if want := 1 + MaxPendingEvents + 2; total != want {
		t.Errorf("delivered %d events in %v, want %d", total, sizes, want)
	}
	evs := s.all()
	var dropped []map[string]any
	for i, ev := range evs {
		switch ev["t"] {
		case "events_dropped":
			dropped = append(dropped, ev)
			if i != 1 {
				t.Errorf("events_dropped at %d, want first of the second payload", i)
			}
		case "flow_update":
			if ev["id"] == 1.0 && ev["up"] != 99.0 {
				t.Errorf("update of flow 1 = %v, want the merged counter 99", ev)
			}
		}
	}
	if len(dropped) != 1 || dropped[0]["n"] != float64(extra) {
		t.Errorf("events_dropped = %v, want one with n=%d", dropped, extra)
	}
	if evs[len(evs)-1]["t"] != "engine_error" {
		t.Errorf("last event = %v, want the fatal engine_error", evs[len(evs)-1])
	}
}

// TestBatcherDNSUpstreamNeverDropped (B-3): with the queue full a
// dns_upstream event is queued all the same (one beyond the limit), and a
// later one replaces it while it waits, so the app always gets the last
// state; with room every change is queued, in order.
func TestBatcherDNSUpstreamNeverDropped(t *testing.T) {
	const limit = 4
	run := func(t *testing.T, emit func(b *batcher), wantPending int, want []string) {
		t.Helper()
		s := &gateSink{gate: make(chan struct{}), entered: make(chan struct{}, 1)}
		b := newBatcher(s, 10*time.Millisecond, quietLog())
		b.limit = limit
		b.Emit(update(0, 1))
		<-s.entered // the goroutine is now blocked in OnEvents with one event
		emit(b)
		if got := b.pending(); got != wantPending {
			t.Errorf("queued %d events, want %d", got, wantPending)
		}
		close(s.gate)
		b.close()
		var states []string
		for _, ev := range s.all() {
			if ev["t"] == "dns_upstream" {
				st, _ := ev["state"].(string)
				if e, ok := ev["err"].(string); ok {
					st += "/" + e
				}
				states = append(states, st)
			}
		}
		if !slices.Equal(states, want) {
			t.Errorf("dns_upstream states %v, want %v", states, want)
		}
	}
	fill := func(b *batcher, n int) {
		for i := range n {
			b.Emit(update(uint32(i+1), 1))
		}
	}
	t.Run("full", func(t *testing.T) {
		run(t, func(b *batcher) {
			fill(b, limit+1) // the last update is dropped
			b.emitDNSUpstream("failing", "timeout")
			b.emitDNSUpstream("failing", "tls_verify")
			if b.droppedTotal() != 1 {
				t.Errorf("dropped %d, want the extra update only", b.droppedTotal())
			}
		}, limit+1, []string{"failing/tls_verify"})
	})
	t.Run("room", func(t *testing.T) {
		run(t, func(b *batcher) {
			b.emitDNSUpstream("ok", "")
			b.emitDNSUpstream("failing", "timeout")
			fill(b, limit-2)
			b.emitDNSUpstream("idle", "") // full: replaces failing/timeout
		}, limit, []string{"ok", "idle"})
	})
}

// TestBatcherSlowSinkLosesNothing: a slow sink that does not block forever
// gets every event.
func TestBatcherSlowSinkLosesNothing(t *testing.T) {
	s := &gateSink{delay: 20 * time.Millisecond}
	b := newBatcher(s, 5*time.Millisecond, quietLog())
	const n = 3000
	for i := range n {
		b.Emit(&flow.Event{Kind: flow.KindOpen, ID: uint32(i + 1), Ts: 1})
		if i%100 == 0 {
			time.Sleep(time.Millisecond)
		}
	}
	b.close()
	if got := len(s.all()); got != n {
		t.Errorf("delivered %d events, want %d", got, n)
	}
	if b.droppedTotal() != 0 {
		t.Errorf("dropped %d", b.droppedTotal())
	}
	seen := map[float64]bool{}
	for _, ev := range s.all() {
		seen[ev["id"].(float64)] = true
	}
	if len(seen) != n {
		t.Errorf("%d distinct ids, want %d", len(seen), n)
	}
}

// TestBatcherInterval: events of one interval go in one payload, and the
// goroutine does not wake up while nothing is queued.
func TestBatcherInterval(t *testing.T) {
	s := &gateSink{}
	b := newBatcher(s, 30*time.Millisecond, quietLog())
	defer b.close()
	for i := range 10 {
		b.Emit(update(uint32(i), 1))
	}
	waitUntil(t, "first payload", func() bool { return b.delivered.Load() == 1 })
	time.Sleep(100 * time.Millisecond)
	if got := b.delivered.Load(); got != 1 {
		t.Errorf("%d payloads, want 1", got)
	}
	// An empty wakeup delivers nothing, so payloads alone would not show a
	// timer that keeps running.
	if got := b.wakeups.Load(); got != 1 {
		t.Errorf("%d timer wakeups, want 1", got)
	}
	if sizes := s.sizes(); len(sizes) != 1 || sizes[0] != 10 {
		t.Errorf("payload sizes %v, want [10]", sizes)
	}
}

// TestBatcherFatalAndBacklogAtOnce: a fatal engine_error does not wait for
// the batch interval, and the backlog ahead of it goes out in consecutive
// full payloads (ADR-065 points 1 and 4).
func TestBatcherFatalAndBacklogAtOnce(t *testing.T) {
	s := &gateSink{}
	b := newBatcher(s, time.Hour, quietLog())
	defer b.close()
	const n = 2*MaxEventsPerPayload + 500
	for i := range n {
		b.Emit(update(uint32(i+1), 1))
	}
	b.emitError(CodeTunRead, true, "fatal")
	waitUntil(t, "backlog and fatal error", func() bool { return len(s.all()) == n+1 })
	if sizes := s.sizes(); len(sizes) != 3 || sizes[0] != MaxEventsPerPayload || sizes[1] != MaxEventsPerPayload {
		t.Errorf("payload sizes %v, want [%d %d %d]", sizes, MaxEventsPerPayload, MaxEventsPerPayload, n+1-2*MaxEventsPerPayload)
	}
	if evs := s.all(); evs[len(evs)-1]["t"] != "engine_error" {
		t.Errorf("last event = %v, want the fatal engine_error", evs[len(evs)-1])
	}
}

func TestBatcherDropsAfterClose(t *testing.T) {
	s := &gateSink{}
	b := newBatcher(s, time.Hour, quietLog())
	b.close()
	b.Emit(update(1, 1))
	b.emitError(CodePanic, true, "late")
	if b.pending() != 0 || len(s.all()) != 0 {
		t.Error("events accepted after close")
	}
}

// TestBatcherDNSEvents: dns events are queued like flow events: never
// blocking, dropped and counted with the queue full, dropped after close.
func TestBatcherDNSEvents(t *testing.T) {
	s := &gateSink{gate: make(chan struct{}), entered: make(chan struct{}, 1)}
	b := newBatcher(s, 10*time.Millisecond, quietLog())
	ev := &dns.Event{Ts: 1, QName: "www.example.org", QType: "A", UID: -1, Via: dns.ViaFake, Origin: dns.OriginResolver}
	b.emitDNS(ev)
	<-s.entered
	start := time.Now()
	for range MaxPendingEvents + 3 {
		b.emitDNS(ev)
	}
	if d := time.Since(start); d > time.Second {
		t.Errorf("emitDNS took %v with a blocked sink", d)
	}
	if got := b.droppedTotal(); got != 3 {
		t.Errorf("dropped = %d, want 3", got)
	}
	close(s.gate)
	b.close()
	b.emitDNS(ev)
	evs := s.all()
	if len(evs) != 1+MaxPendingEvents+1 || evs[0]["t"] != "dns" || evs[0]["qname"] != "www.example.org" {
		t.Errorf("%d events, first %v", len(evs), evs[0])
	}
}

func TestErrorEventJSON(t *testing.T) {
	got := string(errorEventJSON(1764150200000, CodeTunRead, true, `q"uote`))
	want := `{"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"q\"uote"}`
	if got != want {
		t.Errorf("got  %s\nwant %s", got, want)
	}
}

func waitUntil(t testing.TB, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}
