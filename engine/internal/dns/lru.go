// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"sync"
	"time"
)

// expiringLRU is a bounded map with lazy expiry, shared by the IP->name
// cache (cache.go) and the set of ECH public names (echnames.go): no
// timer and no goroutine, an expired entry is dropped when it is looked
// up or when it reaches the end of the LRU list. Safe for concurrent use.
type expiringLRU[K comparable, V comparable] struct {
	max int
	now func() time.Time
	// epoch is the time of creation: expiries are stored as offsets from
	// it (8 bytes instead of a time.Time per entry).
	epoch time.Time

	mu sync.Mutex
	m  map[K]*lruEntry[K, V]
	// head is the most recently used entry, tail the least.
	head, tail *lruEntry[K, V]
}

type lruEntry[K comparable, V comparable] struct {
	key        K
	val        V
	expires    time.Duration // since epoch
	prev, next *lruEntry[K, V]
}

func newExpiringLRU[K comparable, V comparable](max int, now func() time.Time) *expiringLRU[K, V] {
	if now == nil {
		now = time.Now
	}
	return &expiringLRU[K, V]{max: max, now: now, epoch: now(), m: make(map[K]*lruEntry[K, V])}
}

// ttlLife is the lifetime of an entry learnt from a record with ttl
// seconds: max(min(TTL, 1 day), 60 s) + 1 h (ADR-039 point 5, ADR-072).
func ttlLife(ttl uint32) time.Duration {
	return max(min(time.Duration(ttl)*time.Second, maxTTL), minTTL) + ttlGrace
}

// Lifetime of the learnt entries (ADR-039 point 5, ADR-072): the TTL is
// honoured with a floor of a minute and a ceiling of a day, plus an hour
// of grace, because the connection may come long after the answer (the
// resolver of the app caches it). The ceiling keeps a forged or careless
// TTL (up to 2^32-1 s, 136 years) from pinning an entry for the whole
// run.
const (
	minTTL   = 60 * time.Second
	maxTTL   = 24 * time.Hour
	ttlGrace = time.Hour
)

// put stores val for key with a lifetime of life. An entry with the same
// value keeps the later expiry of the two; a new value replaces the old
// one with its own expiry (the latest answer wins). The entry becomes the
// most recently used.
func (l *expiringLRU[K, V]) put(key K, val V, life time.Duration) {
	l.putUnless(key, val, life, nil)
}

// putUnless is put, except that an unexpired entry for which keep (if not
// nil) returns true is left as it is: same value, same expiry, same place
// in the LRU list.
func (l *expiringLRU[K, V]) putUnless(key K, val V, life time.Duration, keep func(old V) bool) {
	now := l.now().Sub(l.epoch)
	expires := now + life
	l.mu.Lock()
	defer l.mu.Unlock()
	if e, ok := l.m[key]; ok {
		if keep != nil && now < e.expires && keep(e.val) {
			return
		}
		if e.val != val || expires > e.expires {
			e.val, e.expires = val, expires
		}
		l.moveToFront(e)
		return
	}
	// Room first: expired entries at the end of the list, then the least
	// recently used one.
	for l.tail != nil && (len(l.m) >= l.max || now >= l.tail.expires) {
		l.remove(l.tail)
	}
	e := &lruEntry[K, V]{key: key, val: val, expires: expires}
	l.m[key] = e
	l.pushFront(e)
}

// get returns the unexpired value of key; a hit makes it the most
// recently used, an expired entry is dropped.
func (l *expiringLRU[K, V]) get(key K) (V, bool) {
	now := l.now().Sub(l.epoch)
	l.mu.Lock()
	defer l.mu.Unlock()
	e, ok := l.m[key]
	if !ok {
		var zero V
		return zero, false
	}
	if now >= e.expires {
		l.remove(e)
		var zero V
		return zero, false
	}
	l.moveToFront(e)
	return e.val, true
}

// len returns the number of entries, expired ones not yet dropped
// included.
func (l *expiringLRU[K, V]) len() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.m)
}

func (l *expiringLRU[K, V]) pushFront(e *lruEntry[K, V]) {
	e.prev, e.next = nil, l.head
	if l.head != nil {
		l.head.prev = e
	}
	l.head = e
	if l.tail == nil {
		l.tail = e
	}
}

func (l *expiringLRU[K, V]) unlink(e *lruEntry[K, V]) {
	if e.prev != nil {
		e.prev.next = e.next
	} else {
		l.head = e.next
	}
	if e.next != nil {
		e.next.prev = e.prev
	} else {
		l.tail = e.prev
	}
	e.prev, e.next = nil, nil
}

func (l *expiringLRU[K, V]) moveToFront(e *lruEntry[K, V]) {
	if l.head == e {
		return
	}
	l.unlink(e)
	l.pushFront(e)
}

func (l *expiringLRU[K, V]) remove(e *lruEntry[K, V]) {
	l.unlink(e)
	delete(l.m, e.key)
}
