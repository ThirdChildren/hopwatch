// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"sync"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
)

// ECH public names (ADR-066, update of 2026-12-03). The relay collects the
// public_name of every ECHConfig published in the HTTPS and SVCB records
// of the answers it forwards. A ClientHello with ECH whose outer
// server_name is one of them goes to a client-facing server (a CDN front):
// the name is usually not the destination and the flow reports it as
// echFront. Usually, not always: the public_name is chosen by the owner of
// the domain (it may be the domain itself), and an answer of a plain-text
// resolver can be spoofed.

// Limits of the ECH public names.
const (
	// DefaultMaxECHNames bounds the set; the least recently used name goes
	// first.
	DefaultMaxECHNames = 1024
	// ECHNameMinTTL is the smallest TTL honoured and ECHNameGrace is added
	// to every TTL, as for the IP->name cache (ADR-039 point 5): a name
	// stays known for max(min(TTL, ECHNameMaxTTL), 60 s) + 1 h. The cap
	// keeps a forged or careless TTL (up to 2^32-1 s, 136 years) from
	// pinning a name for the whole run.
	ECHNameMinTTL = 60 * time.Second
	ECHNameMaxTTL = 24 * time.Hour
	ECHNameGrace  = time.Hour
	// maxECHConfigs bounds the configurations read from one ECHConfigList,
	// maxNamesPerMessage the public names taken from one DNS message.
	maxECHConfigs      = 16
	maxNamesPerMessage = 16
)

// echVersion is the ECHConfig version of RFC 9849 (draft-ietf-tls-esni-13
// and later); configurations of other versions are skipped.
const echVersion = 0xfe0d

// ECHNames is a bounded set of ECH public names with lazy expiry: no timer,
// an expired name is dropped when it is looked up or reaches the end of the
// LRU list. Safe for concurrent use. The zero value is not usable; use
// NewECHNames.
type ECHNames struct {
	max int
	now func() time.Time

	mu    sync.Mutex
	names map[string]*echName
	// head is the most recently used name, tail the least.
	head, tail *echName
}

type echName struct {
	name       string
	expires    time.Time
	prev, next *echName
}

// NewECHNames returns an empty set of at most max names (DefaultMaxECHNames
// if max <= 0). now is the clock (time.Now if nil; tests pass a fake one).
func NewECHNames(max int, now func() time.Time) *ECHNames {
	if max <= 0 {
		max = DefaultMaxECHNames
	}
	if now == nil {
		now = time.Now
	}
	return &ECHNames{max: max, now: now, names: make(map[string]*echName)}
}

// Add records name (already validated and in lower case) with the TTL of
// its record. A name already present gets the later expiry of the two.
func (s *ECHNames) Add(name string, ttl uint32) {
	if s == nil || name == "" {
		return
	}
	now := s.now()
	life := max(min(time.Duration(ttl)*time.Second, ECHNameMaxTTL), ECHNameMinTTL) + ECHNameGrace
	expires := now.Add(life)
	s.mu.Lock()
	defer s.mu.Unlock()
	if e, ok := s.names[name]; ok {
		if expires.After(e.expires) {
			e.expires = expires
		}
		s.moveToFront(e)
		return
	}
	// Room first: expired names at the end of the list, then the least
	// recently used one.
	for s.tail != nil && (len(s.names) >= s.max || !now.Before(s.tail.expires)) {
		s.remove(s.tail)
	}
	e := &echName{name: name, expires: expires}
	s.names[name] = e
	s.pushFront(e)
}

// Contains reports whether name is a known, unexpired ECH public name. A
// hit makes the name the most recently used.
func (s *ECHNames) Contains(name string) bool {
	if s == nil || name == "" {
		return false
	}
	now := s.now()
	s.mu.Lock()
	defer s.mu.Unlock()
	e, ok := s.names[name]
	if !ok {
		return false
	}
	if !now.Before(e.expires) {
		s.remove(e)
		return false
	}
	s.moveToFront(e)
	return true
}

// Len returns the number of names held, expired ones not yet dropped
// included.
func (s *ECHNames) Len() int {
	if s == nil {
		return 0
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.names)
}

func (s *ECHNames) pushFront(e *echName) {
	e.prev, e.next = nil, s.head
	if s.head != nil {
		s.head.prev = e
	}
	s.head = e
	if s.tail == nil {
		s.tail = e
	}
}

func (s *ECHNames) unlink(e *echName) {
	if e.prev != nil {
		e.prev.next = e.next
	} else {
		s.head = e.next
	}
	if e.next != nil {
		e.next.prev = e.prev
	} else {
		s.tail = e.prev
	}
	e.prev, e.next = nil, nil
}

func (s *ECHNames) moveToFront(e *echName) {
	if s.head == e {
		return
	}
	s.unlink(e)
	s.pushFront(e)
}

func (s *ECHNames) remove(e *echName) {
	s.unlink(e)
	delete(s.names, e.name)
}

// ParseECHConfigList calls fn with the public_name of every ECHConfig of
// version 0xfe0d in an ECHConfigList (the value of the "ech" SvcParam,
// RFC 9460 section 7 and RFC 9849 section 4), at most maxECHConfigs
// configurations. Configurations of other versions are skipped with their
// length; a malformed configuration is skipped, and a list whose length
// does not match the data yields nothing. Names that are not valid DNS
// names (ADR-067 rules, sniff.HostName) are dropped; the others are passed
// in lower case without the trailing dot. It never panics on any input.
func ParseECHConfigList(b []byte, fn func(publicName string)) {
	r := reader{b: b}
	list := r.vec16()
	if r.bad || len(r.b) != 0 {
		return
	}
	lr := reader{b: list}
	for n := 0; n < maxECHConfigs && len(lr.b) > 0; n++ {
		version := lr.u16()
		contents := lr.vec16()
		if lr.bad {
			return
		}
		if version != echVersion {
			continue
		}
		if name, ok := publicName(contents); ok {
			fn(name)
		}
	}
}

// publicName parses ECHConfigContents and returns its validated
// public_name.
func publicName(contents []byte) (string, bool) {
	c := reader{b: contents}
	c.u8()    // HpkeKeyConfig.config_id
	c.u16()   // kem_id
	c.vec16() // public_key
	suites := c.vec16()
	c.u8() // maximum_name_length
	name := c.vec8()
	c.vec16() // extensions
	if c.bad || len(c.b) != 0 || len(suites) == 0 || len(suites)%4 != 0 {
		return "", false
	}
	return sniff.HostName(name)
}

// reader is a bounds-checked cursor over a TLS-style structure. After the
// first out-of-range read bad is set and every read returns zero values.
type reader struct {
	b   []byte
	bad bool
}

func (r *reader) next(n int) []byte {
	if r.bad || n > len(r.b) {
		r.bad = true
		return nil
	}
	v := r.b[:n]
	r.b = r.b[n:]
	return v
}

func (r *reader) u8() int {
	v := r.next(1)
	if v == nil {
		return 0
	}
	return int(v[0])
}

func (r *reader) u16() int {
	v := r.next(2)
	if v == nil {
		return 0
	}
	return int(v[0])<<8 | int(v[1])
}

func (r *reader) vec8() []byte  { return r.next(r.u8()) }
func (r *reader) vec16() []byte { return r.next(r.u16()) }
