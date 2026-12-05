// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"net/netip"
	"time"
)

// DefaultCacheEntries bounds the IP->name cache (ADR-039 point 5): about
// 2 MB at most (an entry is about 120 bytes with its map slot, plus the
// name, shared by the addresses of one answer).
const DefaultCacheEntries = 16384

// Cache maps the addresses of the DNS answers to the name the app asked
// for (ADR-039 point 5): the question of the query, not the final name of
// a CNAME chain, because that is the name the app connects to. For each
// address the latest answer wins. An entry lives max(min(TTL, 1 day),
// 60 s) + 1 h from the answer (the TTL of the record of that address);
// the least recently used entry goes first when the cache is full. No
// timer: expired entries are dropped when looked up or when they reach the
// end of the LRU list. Safe for concurrent use; a nil *Cache is empty.
type Cache struct {
	l *expiringLRU[netip.Addr, string]
}

// NewCache returns an empty cache of at most max entries
// (DefaultCacheEntries if max <= 0). now is the clock (time.Now if nil;
// tests pass a fake one).
func NewCache(max int, now func() time.Time) *Cache {
	if max <= 0 {
		max = DefaultCacheEntries
	}
	return &Cache{l: newExpiringLRU[netip.Addr, string](max, now)}
}

// cacheKey normalises an address: IPv4-mapped IPv6 as IPv4, no zone.
func cacheKey(a netip.Addr) netip.Addr { return a.Unmap().WithZone("") }

// Add records that the answer for name (validated, lower case) holds the
// address a, from a record with ttl seconds.
func (c *Cache) Add(a netip.Addr, name string, ttl uint32) {
	if c == nil || !a.IsValid() || name == "" {
		return
	}
	c.l.put(cacheKey(a), name, ttlLife(ttl))
}

// Lookup returns the name of the latest unexpired answer holding a, or "".
// A hit makes the entry the most recently used.
func (c *Cache) Lookup(a netip.Addr) string {
	if c == nil || !a.IsValid() {
		return ""
	}
	name, _ := c.l.get(cacheKey(a))
	return name
}

// Len returns the number of entries (Stats.dnsCacheEntries), expired ones
// not yet dropped included.
func (c *Cache) Len() int {
	if c == nil {
		return 0
	}
	return c.l.len()
}
