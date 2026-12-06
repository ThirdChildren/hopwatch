// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"net/netip"
	"time"
)

// DefaultCacheEntries bounds the IP->name cache (ADR-039 point 5): about
// 3.1 MB at most, measured with a distinct name of 32 bytes per entry (an
// entry is about 160 bytes with its map slot, plus the name, shared by the
// addresses of one answer).
const DefaultCacheEntries = 16384

// Cache maps the addresses of the DNS answers to the name the app asked
// for (ADR-039 point 5): the question of the query, not the final name of
// a CNAME chain, because that is the name the app connects to. For each
// address the latest answer wins, with one exception (finding 57 of
// docs/plans/M1.md §13): an answer observed passively on the UDP/53 flow
// of an app (AddPassive) never replaces an unexpired entry learnt from the
// fake DNS (Add), so an app with its own DNS server cannot rename the
// addresses that the other apps resolved through HopWatch. An entry lives
// max(min(TTL, 1 day), 60 s) + 1 h from the answer (the TTL of the record
// of that address); the least recently used entry goes first when the
// cache is full. No timer: expired entries are dropped when looked up or
// when they reach the end of the LRU list. Safe for concurrent use; a nil
// *Cache is empty.
type Cache struct {
	l *expiringLRU[netip.Addr, cacheName]
}

// cacheName is the value of a cache entry: the name, and whether it comes
// from a passive answer (an app's own DNS) rather than from the fake DNS.
type cacheName struct {
	name    string
	passive bool
}

// NewCache returns an empty cache of at most max entries
// (DefaultCacheEntries if max <= 0). now is the clock (time.Now if nil;
// tests pass a fake one).
func NewCache(max int, now func() time.Time) *Cache {
	if max <= 0 {
		max = DefaultCacheEntries
	}
	return &Cache{l: newExpiringLRU[netip.Addr, cacheName](max, now)}
}

// cacheKey normalises an address: IPv4-mapped IPv6 as IPv4, no zone.
func cacheKey(a netip.Addr) netip.Addr { return a.Unmap().WithZone("") }

// Add records that the answer of the fake DNS for name (validated, lower
// case) holds the address a, from a record with ttl seconds. It replaces
// any entry of a, passive ones included.
func (c *Cache) Add(a netip.Addr, name string, ttl uint32) {
	c.add(a, cacheName{name: name}, ttl)
}

// AddPassive records an answer observed on the UDP/53 flow of an app
// towards its own DNS server, like Add, except that an unexpired entry
// learnt from the fake DNS stays as it is (name and expiry): the passive
// answer only names addresses that the fake DNS has not named, or whose
// name has expired. A passive entry replaces another passive entry (the
// latest answer wins, whatever the app).
func (c *Cache) AddPassive(a netip.Addr, name string, ttl uint32) {
	c.add(a, cacheName{name: name, passive: true}, ttl)
}

func (c *Cache) add(a netip.Addr, v cacheName, ttl uint32) {
	if c == nil || !a.IsValid() || v.name == "" {
		return
	}
	var keep func(cacheName) bool
	if v.passive {
		keep = keepFakeEntry
	}
	c.l.putUnless(cacheKey(a), v, ttlLife(ttl), keep)
}

// keepFakeEntry tells AddPassive to leave an unexpired entry of the fake
// DNS untouched.
func keepFakeEntry(old cacheName) bool { return !old.passive }

// Lookup returns the name of the latest unexpired answer holding a, or "".
// A hit makes the entry the most recently used.
func (c *Cache) Lookup(a netip.Addr) string {
	if c == nil || !a.IsValid() {
		return ""
	}
	v, _ := c.l.get(cacheKey(a))
	return v.name
}

// Len returns the number of entries (Stats.dnsCacheEntries), expired ones
// not yet dropped included.
func (c *Cache) Len() int {
	if c == nil {
		return 0
	}
	return c.l.len()
}
