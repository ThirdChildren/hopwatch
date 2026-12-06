// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"fmt"
	"net/netip"
	"runtime"
	"testing"
	"time"
)

func addrN(i int) netip.Addr {
	return netip.AddrFrom4([4]byte{10, byte(i >> 16), byte(i >> 8), byte(i)})
}

// TestCacheExpiry: an entry lives max(min(TTL, 1 day), 60 s) + 1 h (fake
// clock); the same name keeps the later expiry, a new name replaces the
// old one with its own expiry (the latest answer wins).
func TestCacheExpiry(t *testing.T) {
	clk := newFakeClock()
	c := NewCache(0, clk.now)
	a, b, d := addrN(1), addrN(2), addrN(3)
	c.Add(a, "short.example", 5)   // 60 s + 1 h
	c.Add(b, "long.example", 7200) // 2 h + 1 h
	c.Add(d, "forever.example", 0xffffffff)
	if c.Lookup(a) != "short.example" || c.Lookup(b) != "long.example" || c.Lookup(addrN(9)) != "" {
		t.Fatal("entries just added")
	}
	clk.advance(time.Hour + 59*time.Second)
	if c.Lookup(a) != "short.example" {
		t.Error("expired before max(TTL, 60 s) + 1 h")
	}
	clk.advance(time.Second)
	if c.Lookup(a) != "" {
		t.Error("not expired at max(TTL, 60 s) + 1 h")
	}
	if c.Len() != 2 {
		t.Errorf("Len = %d after the lazy removal, want 2", c.Len())
	}
	clk.advance(2 * time.Hour)
	if c.Lookup(b) != "" {
		t.Error("TTL of 2 h not honoured")
	}
	// The TTL is capped at a day: 3 h 1 min have passed so far.
	clk.advance(25*time.Hour - time.Second - (3*time.Hour + time.Minute)) // 25 h - 1 s since the answer
	if c.Lookup(d) != "forever.example" {
		t.Error("expired before 24 h + 1 h")
	}
	clk.advance(time.Second)
	if c.Lookup(d) != "" {
		t.Error("TTL 0xffffffff not capped at 24 h + 1 h")
	}

	// Same name: the later expiry wins; another name: it replaces.
	c.Add(a, "same.example", 3600)
	c.Add(a, "same.example", 1)
	clk.advance(time.Hour + 30*time.Minute)
	if c.Lookup(a) != "same.example" {
		t.Error("a shorter TTL shortened the entry")
	}
	c.Add(a, "other.example", 1)
	if c.Lookup(a) != "other.example" {
		t.Error("the latest answer did not win")
	}
	clk.advance(time.Hour + time.Minute)
	if c.Lookup(a) != "" {
		t.Error("a new name kept the expiry of the old one")
	}
}

// TestCachePassiveDoesNotOverrideFake (finding 57): an answer observed on
// the flow of an app towards its own DNS server never renames an address
// that the fake DNS named and whose entry is still valid (name and expiry
// unchanged); once that entry has expired the passive answer enters; a
// passive entry is replaced by an answer of the fake DNS, and by a later
// passive answer.
func TestCachePassiveDoesNotOverrideFake(t *testing.T) {
	clk := newFakeClock()
	c := NewCache(0, clk.now)
	a := addrN(1)

	// Valid fake entry + passive answer: the name stays, and the passive
	// answer does not extend its life either.
	c.Add(a, "bank.example", 60) // 60 s + 1 h
	c.AddPassive(a, "tracker.example", 7200)
	if got := c.Lookup(a); got != "bank.example" {
		t.Errorf("Lookup after a passive answer = %q, want bank.example", got)
	}
	c.AddPassive(a, "bank.example", 7200) // same name: no longer life
	clk.advance(time.Hour + time.Minute - time.Second)
	c.AddPassive(a, "tracker.example", 7200)
	if got := c.Lookup(a); got != "bank.example" {
		t.Errorf("Lookup 1 s before the expiry after a passive answer = %q, want bank.example", got)
	}
	clk.advance(time.Second)
	if got := c.Lookup(a); got != "" {
		t.Errorf("Lookup at the expiry of the fake entry = %q: a passive answer extended it", got)
	}

	// Expired fake entry: the passive answer enters.
	c.Add(a, "bank.example", 60)
	clk.advance(time.Hour + time.Minute)
	c.AddPassive(a, "tracker.example", 60)
	if got := c.Lookup(a); got != "tracker.example" {
		t.Errorf("Lookup after the expiry of the fake entry = %q, want tracker.example", got)
	}

	// Passive, then fake: the fake DNS wins, also with the same name,
	// and a later passive answer no longer renames the address.
	b := addrN(2)
	c.AddPassive(b, "app-own.example", 7200)
	c.Add(b, "fake.example", 60)
	c.AddPassive(b, "app-own.example", 7200)
	if got := c.Lookup(b); got != "fake.example" {
		t.Errorf("Lookup after passive then fake = %q, want fake.example", got)
	}
	d := addrN(3)
	c.AddPassive(d, "same.example", 7200)
	c.Add(d, "same.example", 60)
	c.AddPassive(d, "other.example", 7200)
	if got := c.Lookup(d); got != "same.example" {
		t.Errorf("Lookup after passive then fake with the same name = %q, want same.example", got)
	}

	// Passive over passive: the latest answer wins (as for the fake DNS).
	e := addrN(4)
	c.AddPassive(e, "first.example", 60)
	c.AddPassive(e, "second.example", 60)
	if got := c.Lookup(e); got != "second.example" {
		t.Errorf("Lookup after two passive answers = %q, want second.example", got)
	}

	// The fake DNS still replaces its own entries (latest answer wins).
	c.Add(a, "bank.example", 60)
	c.Add(a, "new-bank.example", 60)
	if got := c.Lookup(a); got != "new-bank.example" {
		t.Errorf("Lookup after two fake answers = %q, want new-bank.example", got)
	}

	var nilCache *Cache
	nilCache.AddPassive(a, "x.example", 60)
	if nilCache.Lookup(a) != "" {
		t.Error("nil cache")
	}
}

// TestCachePassiveRejectDoesNotTouchLRU: a passive answer rejected by an
// unexpired entry of the fake DNS leaves the entry where it was in the
// LRU list (finding 57): a rejected answer is not a use, so an app cannot
// keep a fake DNS entry alive by repeating answers for its address.
func TestCachePassiveRejectDoesNotTouchLRU(t *testing.T) {
	c := NewCache(3, newFakeClock().now)
	c.Add(addrN(1), "a.example", 3600)
	c.Add(addrN(2), "b.example", 3600)
	c.Add(addrN(3), "c.example", 3600)
	c.AddPassive(addrN(1), "x.example", 3600) // rejected
	c.Add(addrN(4), "d.example", 3600)        // evicts the least recently used
	if got := c.Lookup(addrN(1)); got != "" {
		t.Errorf("Lookup(1) = %q: the rejected passive answer moved the entry to the front", got)
	}
	if c.Lookup(addrN(2)) == "" || c.Lookup(addrN(4)) == "" {
		t.Error("entry 2 or 4 evicted instead of entry 1")
	}
}

// TestCachePassiveAfterEviction pins a residual risk declared in the ADR
// of finding 57 (residual e): a valid entry of the fake DNS evicted from a
// cache full of passive entries no longer protects its address, and a
// later passive answer names it. A future fix (for example a separate
// budget for the passive entries) must change this test explicitly.
func TestCachePassiveAfterEviction(t *testing.T) {
	c := NewCache(3, newFakeClock().now)
	c.Add(addrN(1), "fake.example", 3600)
	for i := 2; i <= 4; i++ {
		c.AddPassive(addrN(i), fmt.Sprintf("passive-%d.example", i), 3600)
	}
	if got := c.Lookup(addrN(1)); got != "" {
		t.Fatalf("Lookup(1) = %q, want the fake entry evicted by the passive ones", got)
	}
	c.AddPassive(addrN(1), "decoy.example", 3600)
	if got := c.Lookup(addrN(1)); got != "decoy.example" {
		t.Errorf("Lookup(1) = %q, want decoy.example (current behaviour, residual e)", got)
	}
}

// TestCacheKeys: IPv4-mapped IPv6 and zones are normalised; invalid input
// is ignored; a nil cache is empty.
func TestCacheKeys(t *testing.T) {
	c := NewCache(0, nil)
	c.Add(netip.MustParseAddr("::ffff:192.0.2.1"), "mapped.example", 60)
	if c.Lookup(netip.MustParseAddr("192.0.2.1")) != "mapped.example" {
		t.Error("IPv4-mapped address not normalised")
	}
	c.Add(netip.MustParseAddr("fe80::1%wlan0"), "zone.example", 60)
	if c.Lookup(netip.MustParseAddr("fe80::1")) != "zone.example" {
		t.Error("zone not removed")
	}
	c.Add(netip.Addr{}, "invalid.example", 60)
	c.Add(addrN(1), "", 60)
	if c.Len() != 2 || c.Lookup(netip.Addr{}) != "" {
		t.Errorf("invalid input stored: Len %d", c.Len())
	}
	var nilCache *Cache
	nilCache.Add(addrN(1), "x.example", 60)
	if nilCache.Lookup(addrN(1)) != "" || nilCache.Len() != 0 {
		t.Error("nil cache")
	}
}

// TestCacheLimitAndMemory: the cache never holds more than its limit, the
// least recently used entry goes first (a lookup counts as a use), expired
// entries at the end of the list are dropped by an insertion even with
// room left (no timer), and a full default cache stays within the memory
// of ADR-039 point 5 (about 3.1 MB measured, finding 57).
func TestCacheLimitAndMemory(t *testing.T) {
	clk := newFakeClock()
	c := NewCache(3, clk.now)
	c.Add(addrN(1), "a.example", 3600)
	c.Add(addrN(2), "b.example", 3600)
	c.Add(addrN(3), "c.example", 3600)
	c.Lookup(addrN(1))
	c.Add(addrN(4), "d.example", 3600)
	if c.Len() != 3 || c.Lookup(addrN(2)) != "" || c.Lookup(addrN(1)) == "" || c.Lookup(addrN(4)) == "" {
		t.Fatalf("LRU eviction: Len %d", c.Len())
	}

	lazy := NewCache(3, clk.now)
	lazy.Add(addrN(5), "short.example", 1) // the least recently used, expires first
	lazy.Add(addrN(6), "long.example", 3600)
	clk.advance(time.Hour + time.Minute)
	lazy.Add(addrN(7), "new.example", 3600)
	if lazy.Len() != 2 || lazy.Lookup(addrN(6)) == "" || lazy.Lookup(addrN(7)) == "" {
		t.Errorf("expired tail not dropped on insertion: Len %d", lazy.Len())
	}

	var before, after runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&before)
	full := NewCache(0, nil)
	// A distinct name of 32 bytes per entry, like the names of real
	// answers (each parsed into its own string).
	for i := range 3 * DefaultCacheEntries {
		full.Add(addrN(i), fmt.Sprintf("host-%06d.cdn.example-name.org", i), 300)
	}
	runtime.GC()
	runtime.ReadMemStats(&after)
	if full.Len() != DefaultCacheEntries {
		t.Errorf("Len = %d, want %d", full.Len(), DefaultCacheEntries)
	}
	if grown := int64(after.HeapAlloc) - int64(before.HeapAlloc); grown > 4<<20 {
		t.Errorf("a full cache takes %d bytes, want well under 4 MiB", grown)
	} else {
		t.Logf("a full cache of %d entries takes about %d bytes", DefaultCacheEntries, grown)
	}
	runtime.KeepAlive(full)
}

func BenchmarkCacheLookup(b *testing.B) {
	c := NewCache(0, nil)
	for i := range DefaultCacheEntries {
		c.Add(addrN(i), "www.example.org", 300)
	}
	a := addrN(4242)
	b.ReportAllocs()
	for b.Loop() {
		c.Lookup(a)
	}
}

func BenchmarkCacheAdd(b *testing.B) {
	c := NewCache(0, nil)
	b.ReportAllocs()
	for i := 0; b.Loop(); i++ {
		c.Add(addrN(i%(2*DefaultCacheEntries)), "www.example.org", 300)
	}
}
