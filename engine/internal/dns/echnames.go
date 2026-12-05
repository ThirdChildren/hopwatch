// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
)

// ECH public names (ADR-066, update of 2026-12-03; ADR-072, ADR-075). The
// engine collects the public_name of every ECHConfig published in the
// HTTPS and SVCB records of the answers it forwards (relay) or observes
// (passive, M1-P5b). A ClientHello with ECH whose outer server_name is a
// known front goes to a client-facing server (a CDN front): the name is
// usually not the destination and the flow reports it as echFront.
// Usually, not always: the public_name is chosen by the owner of the
// domain (it may be the domain itself), and an answer of a plain-text
// resolver can be spoofed. The known fronts are this set (the names learnt
// in the run) plus the curated table and the echFronts of the
// configuration (Fronts, echfronts.go), which never expire.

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
	ECHNameMinTTL = minTTL
	ECHNameMaxTTL = maxTTL
	ECHNameGrace  = ttlGrace
	// maxECHConfigs bounds the configurations read from one ECHConfigList,
	// maxNamesPerMessage the public names taken from one DNS message.
	maxECHConfigs      = 16
	maxNamesPerMessage = 16
)

// echVersion is the ECHConfig version of RFC 9849 (draft-ietf-tls-esni-13
// and later); configurations of other versions are skipped.
const echVersion = 0xfe0d

// ECHNames is the bounded set of the ECH public names learnt in the run
// (ADR-072), with lazy expiry: no timer, an expired name is dropped when it
// is looked up or reaches the end of the LRU list. Safe for concurrent
// use; a nil *ECHNames is an empty set. Use NewECHNames.
type ECHNames struct {
	l *expiringLRU[string, struct{}]
}

// NewECHNames returns an empty set of at most max names (DefaultMaxECHNames
// if max <= 0). now is the clock (time.Now if nil; tests pass a fake one).
func NewECHNames(max int, now func() time.Time) *ECHNames {
	if max <= 0 {
		max = DefaultMaxECHNames
	}
	return &ECHNames{l: newExpiringLRU[string, struct{}](max, now)}
}

// Add records name (already validated and in lower case) with the TTL of
// its record. A name already present gets the later expiry of the two.
func (s *ECHNames) Add(name string, ttl uint32) {
	if s == nil || name == "" {
		return
	}
	s.l.put(name, struct{}{}, ttlLife(ttl))
}

// Contains reports whether name is a known, unexpired ECH public name. A
// hit makes the name the most recently used.
func (s *ECHNames) Contains(name string) bool {
	if s == nil || name == "" {
		return false
	}
	_, ok := s.l.get(name)
	return ok
}

// Len returns the number of names held, expired ones not yet dropped
// included.
func (s *ECHNames) Len() int {
	if s == nil {
		return 0
	}
	return s.l.len()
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
