// SPDX-License-Identifier: GPL-3.0-or-later

package flow

import (
	"time"
)

// The update timer is the only timer of the tracker (ADR-040 point 3): it
// runs only while at least one flow is dirty, like the TCP sweeper of
// ADR-027, so an idle engine never wakes up for it.
//
// A record is put on the dirty list by its first change after an update
// (Record.markDirty); the timer fires one interval after the list became
// non-empty, emits one flow_update per dirty record and goes back to sleep
// if nothing changed in the meantime. A flow therefore gets at most one
// update per interval.

// maxKeptBatch is the largest dirty-list buffer kept between periods.
const maxKeptBatch = 1024

// addDirty appends r to the dirty list and wakes the timer goroutine when
// the list was empty.
func (t *Tracker) addDirty(r *Record) {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return
	}
	t.dirty = append(t.dirty, r)
	first := len(t.dirty) == 1
	t.mu.Unlock()
	if first {
		select {
		case t.kick <- struct{}{}:
		default:
		}
	}
}

func (t *Tracker) runUpdates() {
	defer close(t.done)
	defer func() {
		if r := recover(); r != nil {
			t.log.Error("recovered panic in flow updates")
		}
	}()
	var batch []*Record
	for {
		select {
		case <-t.kick:
		case <-t.stop:
			return
		}
		timer := time.NewTimer(time.Duration(t.interval.Load()))
		select {
		case <-timer.C:
		case <-t.stop:
			timer.Stop()
			return
		}
		t.wakeups.Add(1)
		t.mu.Lock()
		batch, t.dirty = t.dirty, batch[:0]
		t.mu.Unlock()
		for i, r := range batch {
			t.emitUpdate(r)
			batch[i] = nil
		}
		if cap(batch) > maxKeptBatch {
			batch = nil // do not keep the buffer of a burst forever
		}
		// If records became dirty while emitting, addDirty has already
		// queued a kick: the loop arms the timer again.
	}
}

// emitUpdate emits a flow_update for r if it has new bytes or metadata.
func (t *Tracker) emitUpdate(r *Record) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return
	}
	// Clear the flag before reading the counters: a byte counted after
	// this point marks the record dirty again for the next period.
	r.dirty.Store(false)
	up, down := r.up.Load(), r.down.Load()
	delta := r.metaDelta
	if up == r.sentUp && down == r.sentDown && delta == (Meta{}) {
		return
	}
	r.sentUp, r.sentDown = up, down
	r.metaDelta = Meta{}
	t.emit.Emit(&Event{Kind: KindUpdate, ID: r.ID, Ts: t.now().UnixMilli(), Up: up, Down: down, Meta: delta})
}
