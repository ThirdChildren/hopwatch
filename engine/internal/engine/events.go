// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"sync"
	"time"
)

// EventSink receives batched events as a JSON array (mobile.EventSink).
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

// maxPendingEvents bounds the queue if the sink is slow; older events are
// kept, newer ones dropped.
const maxPendingEvents = 256

// errorEvent is the engine_error event. Msg never contains addresses,
// domain names or app names.
type errorEvent struct {
	T     string `json:"t"`
	Ts    int64  `json:"ts"`
	Code  string `json:"code"`
	Fatal bool   `json:"fatal"`
	Msg   string `json:"msg"`
}

// batcher delivers events to the sink at most once per interval. It has no
// ticker: the goroutine sleeps until the first event of a batch arrives.
type batcher struct {
	sink     EventSink
	interval time.Duration
	log      *slog.Logger

	mu      sync.Mutex
	pending []json.RawMessage
	dropped int

	kick   chan struct{} // an event was queued
	urgent chan struct{} // deliver now (fatal errors)
	stop   chan struct{}
	done   chan struct{}
}

func newBatcher(sink EventSink, interval time.Duration, log *slog.Logger) *batcher {
	b := &batcher{
		sink:     sink,
		interval: interval,
		log:      log,
		kick:     make(chan struct{}, 1),
		urgent:   make(chan struct{}, 1),
		stop:     make(chan struct{}),
		done:     make(chan struct{}),
	}
	go b.run()
	return b
}

func (b *batcher) emitError(code string, fatal bool, msg string) {
	ev, err := json.Marshal(errorEvent{T: "engine_error", Ts: time.Now().UnixMilli(), Code: code, Fatal: fatal, Msg: msg})
	if err != nil {
		return
	}
	b.mu.Lock()
	if len(b.pending) >= maxPendingEvents {
		b.dropped++
		b.mu.Unlock()
		return
	}
	b.pending = append(b.pending, ev)
	b.mu.Unlock()
	signal(b.kick)
	if fatal {
		signal(b.urgent)
	}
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
			b.deliver()
			continue
		case <-b.stop:
			b.deliver()
			return
		}
		t := time.NewTimer(b.interval)
		select {
		case <-t.C:
		case <-b.urgent:
			t.Stop()
		case <-b.stop:
			t.Stop()
			b.deliver()
			return
		}
		b.deliver()
	}
}

func (b *batcher) deliver() {
	b.mu.Lock()
	evs := b.pending
	b.pending = nil
	dropped := b.dropped
	b.dropped = 0
	b.mu.Unlock()
	if dropped > 0 {
		b.log.Warn("events dropped", "n", dropped)
	}
	if len(evs) == 0 {
		return
	}
	var buf bytes.Buffer
	buf.WriteByte('[')
	for i, ev := range evs {
		if i > 0 {
			buf.WriteByte(',')
		}
		buf.Write(ev)
	}
	buf.WriteByte(']')
	defer func() {
		if r := recover(); r != nil {
			b.log.Error("event sink panicked")
		}
	}()
	b.sink.OnEvents(buf.Bytes())
}

// close delivers the pending events and stops the goroutine.
func (b *batcher) close() {
	select {
	case <-b.stop:
	default:
		close(b.stop)
	}
	<-b.done
}
