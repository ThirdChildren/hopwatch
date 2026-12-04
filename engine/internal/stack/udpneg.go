// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"net/netip"
	"time"
)

// Negative entries for failed UDP dials (finding 13 of docs/plans/M1.md,
// ADR-071). Without them every datagram of a 5-tuple whose dial
// fails creates a new association: a flow_open + flow_close(dial_failed)
// pair and an OwnerUID binder call per datagram (EPERM towards the LAN
// without ACCESS_LOCAL_NETWORK, protection refused, IPv6 without a route).
//
// After a failed dial the 5-tuple gets an entry: until its retry time the
// datagrams are dropped without events nor OwnerUID and counted in
// UDPFailedDropped. The first datagram after the retry time dials again
// without asking OwnerUID: a failure emits nothing and doubles the backoff
// (up to udpNegMaxBackoff), a success removes the entry, asks OwnerUID
// once and opens a normal flow. An entry is forgotten after udpNegForget without
// datagrams, the least recently used goes first when the table is full,
// and ResetUpstream empties the table (a new network or a permission just
// granted must be tried at once). Everything is lazy, under Stack.mu: no
// timer, no goroutine.
const (
	udpNegFirstBackoff = time.Second
	udpNegMaxBackoff   = 30 * time.Second
	udpNegForget       = 5 * time.Minute
	// DefaultMaxUDPNegative bounds the table (about 100 bytes an entry).
	DefaultMaxUDPNegative = 1024
)

// udpKey is the 5-tuple of a UDP association (the protocol is implied).
type udpKey struct {
	src, dst netip.AddrPort
}

// udpNeg is the negative entry of a 5-tuple. Guarded by Stack.mu. Times
// are monotonic (Stack.mono).
type udpNeg struct {
	key      udpKey
	backoff  time.Duration
	retryAt  time.Duration
	lastSeen time.Duration
	// retrying is set while a retry dial is in progress.
	retrying bool

	prev, next *udpNeg
}

// udpNegTable is an LRU map of negative entries. Not safe for concurrent
// use: Stack.mu guards it.
type udpNegTable struct {
	max        int
	m          map[udpKey]*udpNeg
	head, tail *udpNeg
}

func newUDPNegTable(max int) *udpNegTable {
	if max <= 0 {
		max = DefaultMaxUDPNegative
	}
	return &udpNegTable{max: max, m: make(map[udpKey]*udpNeg)}
}

// get returns the live entry of k, dropping it if forgotten; a hit makes
// it the most recently used.
func (t *udpNegTable) get(k udpKey, now time.Duration) *udpNeg {
	e, ok := t.m[k]
	if !ok {
		return nil
	}
	if !e.retrying && now-e.lastSeen >= udpNegForget {
		t.remove(e)
		return nil
	}
	t.toFront(e)
	return e
}

// put inserts e (a new entry, or one taken out by clear while its retry
// was in flight), evicting forgotten entries and then the least recently
// used one to stay within the limit.
func (t *udpNegTable) put(e *udpNeg, now time.Duration) {
	if old, ok := t.m[e.key]; ok {
		if old == e {
			t.toFront(e)
			return
		}
		t.remove(old)
	}
	for t.tail != nil && (len(t.m) >= t.max || (!t.tail.retrying && now-t.tail.lastSeen >= udpNegForget)) {
		t.remove(t.tail)
	}
	e.prev, e.next = nil, nil
	t.m[e.key] = e
	t.pushFront(e)
}

// drop removes e if it is still the entry of its key.
func (t *udpNegTable) drop(e *udpNeg) {
	if cur, ok := t.m[e.key]; ok && cur == e {
		t.remove(e)
	}
}

// clear empties the table.
func (t *udpNegTable) clear() {
	clear(t.m)
	t.head, t.tail = nil, nil
}

func (t *udpNegTable) len() int { return len(t.m) }

func (t *udpNegTable) pushFront(e *udpNeg) {
	e.next = t.head
	if t.head != nil {
		t.head.prev = e
	}
	t.head = e
	if t.tail == nil {
		t.tail = e
	}
}

func (t *udpNegTable) unlink(e *udpNeg) {
	if e.prev != nil {
		e.prev.next = e.next
	} else {
		t.head = e.next
	}
	if e.next != nil {
		e.next.prev = e.prev
	} else {
		t.tail = e.prev
	}
	e.prev, e.next = nil, nil
}

func (t *udpNegTable) toFront(e *udpNeg) {
	if t.head != e {
		t.unlink(e)
		t.pushFront(e)
	}
}

func (t *udpNegTable) remove(e *udpNeg) {
	t.unlink(e)
	delete(t.m, e.key)
}

// mono returns the monotonic clock of the negative entries.
func (st *Stack) mono() time.Duration {
	if st.cfg.monoNow != nil {
		return st.cfg.monoNow()
	}
	return time.Duration(st.now())
}

// udpNegCheck runs in handleUDP with st.mu held for a datagram of a new
// association of k. It returns drop true if the datagram must be dropped
// (counted), or the entry to retry (nil: no entry, a first attempt).
func (st *Stack) udpNegCheck(k udpKey) (retry *udpNeg, drop bool) {
	now := st.mono()
	e := st.udpNeg.get(k, now)
	if e == nil {
		return nil, false
	}
	e.lastSeen = now
	if e.retrying || now < e.retryAt {
		st.cnt.UDPFailedDropped.Add(1)
		return nil, true
	}
	return e, false
}

// udpNegFailed records a failed dial of k. retry is the entry retried, nil
// after a first attempt.
func (st *Stack) udpNegFailed(k udpKey, retry *udpNeg) {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing {
		return
	}
	now := st.mono()
	e := retry
	if e == nil {
		e = &udpNeg{key: k, backoff: udpNegFirstBackoff}
	} else {
		e.retrying = false
		e.backoff = min(2*e.backoff, udpNegMaxBackoff)
	}
	e.lastSeen = now
	e.retryAt = now + e.backoff
	st.udpNeg.put(e, now)
}

// udpNegDone ends a retry that did not fail: the dial succeeded (the
// entry goes), was cancelled by a network change or a stop (the table was
// emptied, or is about to be), or panicked (the next datagram is a first
// attempt again).
func (st *Stack) udpNegDone(retry *udpNeg) {
	st.mu.Lock()
	defer st.mu.Unlock()
	retry.retrying = false
	st.udpNeg.drop(retry)
}

// UDPNegEntries returns the number of 5-tuples whose last UDP dial failed
// (Stats.udpNegEntries).
func (st *Stack) UDPNegEntries() int {
	st.mu.Lock()
	defer st.mu.Unlock()
	return st.udpNeg.len()
}
