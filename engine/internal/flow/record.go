// SPDX-License-Identifier: GPL-3.0-or-later

package flow

import (
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

// IP protocol numbers of the flows.
const (
	ProtoTCP = 6
	ProtoUDP = 17
)

// UnknownUID is the UID of a flow whose owner could not be resolved.
const UnknownUID = -1

// Reason is the cause of a flow_close event (docs/ENGINE_API.md).
type Reason string

// Close reasons. The app adds "lost" for the flows left open by a session
// that ended badly; the engine never emits it.
const (
	ReasonFIN           Reason = "fin"            // both directions ended with a FIN
	ReasonRST           Reason = "rst"            // reset by the app or the upstream
	ReasonIdle          Reason = "idle"           // idle timeout (TCP sweeper, UDP deadline)
	ReasonNetworkChange Reason = "network_change" // Stack.ResetUpstream
	ReasonStop          Reason = "stop"           // engine stop
	ReasonError         Reason = "error"          // any other failure
	ReasonDialFailed    Reason = "dial_failed"    // upstream dial failed (with an err class)
)

// Domain sources, in increasing order of priority (ADR-042, ADR-075: sni >
// http > sni_outer > dns). "quic" arrives in M2.
const (
	DomainNone = "none"
	// DomainDNS is the name of the IP->name cache for the destination: a
	// name deduced from the address (another site of a CDN may share it),
	// replaced by any name the flow itself carries.
	DomainDNS = "dns"
	// DomainSNIOuter is the outer server_name of a ClientHello with ECH
	// that is not a known ECH front: with GREASE ECH (the common case) it
	// is the real name, with a real ECH towards an unknown front it is the
	// front. It wins over the DNS name (ADR-075).
	DomainSNIOuter = "sni_outer"
	DomainHTTP     = "http"
	DomainSNI      = "sni"
)

// domainRank orders the domain sources; a name from a lower-ranked source
// never replaces one from a higher-ranked source.
func domainRank(src string) int {
	switch src {
	case DomainSNI:
		return 4
	case DomainHTTP:
		return 3
	case DomainSNIOuter:
		return 2
	case DomainDNS:
		return 1
	default:
		return 0
	}
}

// Geo is the location of the destination (P6, ADR-043). Zero fields are
// unknown and omitted from the events.
type Geo struct {
	CC  string // ISO 3166-1 alpha-2
	ASN uint32
	Org string
	Acc string // "country" or "none" in M1
}

// Meta is the metadata of a flow. In flow_open every set field is
// reported; in flow_update only the fields that changed since the last
// event (see the has* flags).
type Meta struct {
	// Domain and DomainSrc name the destination. DomainSrc is one of the
	// Domain* constants; an empty DomainSrc means "not set".
	Domain    string
	DomainSrc string
	// ALPN and ECH come from the TLS ClientHello; HasTLS says they are set.
	ALPN   string
	ECH    bool
	HasTLS bool
	// ECHFront is the outer server_name of a ClientHello with ECH when it
	// is a known ECH front (ADR-066, ADR-075): the name of the
	// client-facing server, usually not the destination (the public_name
	// is chosen by the owner of the domain, and a plain-text DNS answer
	// can be spoofed). Empty if unset.
	ECHFront string
	// SNIOuter is the outer server_name of a ClientHello with ECH, kept
	// whatever it became (domain or echFront, ADR-075). Empty if unset.
	SNIOuter string
	// DNSName is the name of the IP->name cache for the destination, kept
	// even when the domain comes from another source (ADR-075). Empty if
	// unset.
	DNSName string
	// Geo is set at open (P6).
	Geo *Geo
}

// merge overlays the fields set in m onto dst.
func (m *Meta) mergeInto(dst *Meta) {
	if m.DomainSrc != "" {
		dst.Domain, dst.DomainSrc = m.Domain, m.DomainSrc
	}
	if m.HasTLS {
		dst.ALPN, dst.ECH, dst.HasTLS = m.ALPN, m.ECH, true
	}
	if m.ECHFront != "" {
		dst.ECHFront = m.ECHFront
	}
	if m.SNIOuter != "" {
		dst.SNIOuter = m.SNIOuter
	}
	if m.DNSName != "" {
		dst.DNSName = m.DNSName
	}
	if m.Geo != nil {
		dst.Geo = m.Geo
	}
}

// Record is a tracked flow. The counters are updated by the forwarder on
// every copied chunk with one atomic add; everything else is guarded by mu.
// All methods are safe on a nil *Record (tracking disabled).
type Record struct {
	t *Tracker

	// Immutable after Open.
	ID    uint32
	Proto uint8
	// Src is the app side of the flow as seen on the TUN, Dst the original
	// destination.
	Src, Dst netip.AddrPort
	UID      int32
	Start    time.Time

	up, down atomic.Int64
	// dirty is set when bytes or metadata changed since the last event; the
	// record is then on the tracker's dirty list.
	dirty atomic.Bool

	mu        sync.Mutex
	closed    bool
	meta      Meta // current metadata
	metaDelta Meta // metadata not yet reported
	// sentUp and sentDown are the counters of the last update, so that a
	// record re-marked dirty without new bytes is skipped.
	sentUp, sentDown int64
}

// AddUp counts n payload bytes from the app to the upstream.
func (r *Record) AddUp(n int) {
	if r == nil {
		return
	}
	r.up.Add(int64(n))
	r.markDirty()
}

// AddDown counts n payload bytes from the upstream to the app.
func (r *Record) AddDown(n int) {
	if r == nil {
		return
	}
	r.down.Add(int64(n))
	r.markDirty()
}

// Bytes returns the absolute counters (up, down).
func (r *Record) Bytes() (up, down int64) {
	if r == nil {
		return 0, 0
	}
	return r.up.Load(), r.down.Load()
}

// markDirty puts the record on the dirty list once per update period: only
// the first call after an update takes the tracker lock.
func (r *Record) markDirty() {
	if r.dirty.Load() || !r.dirty.CompareAndSwap(false, true) {
		return
	}
	r.t.addDirty(r)
}

// SetDomain names the destination. A name from a source of lower priority
// than the current one is ignored (sni > http > sni_outer > dns). It
// returns true if the name changed; the change is reported by the next
// flow_update.
func (r *Record) SetDomain(domain, src string) bool {
	if r == nil || domain == "" || domainRank(src) == 0 {
		return false
	}
	r.mu.Lock()
	changed := !r.closed && domainRank(src) >= domainRank(r.meta.DomainSrc) &&
		(domain != r.meta.Domain || src != r.meta.DomainSrc)
	if changed {
		r.meta.Domain, r.meta.DomainSrc = domain, src
		r.metaDelta.Domain, r.metaDelta.DomainSrc = domain, src
	}
	r.mu.Unlock()
	if changed {
		r.forceDirty()
	}
	return changed
}

// SetTLS records the first ALPN value and the presence of ECH from the TLS
// ClientHello; reported by the next flow_update.
func (r *Record) SetTLS(alpn string, ech bool) {
	if r == nil {
		return
	}
	r.mu.Lock()
	changed := !r.closed && (!r.meta.HasTLS || r.meta.ALPN != alpn || r.meta.ECH != ech)
	if changed {
		r.meta.ALPN, r.meta.ECH, r.meta.HasTLS = alpn, ech, true
		r.metaDelta.ALPN, r.metaDelta.ECH, r.metaDelta.HasTLS = alpn, ech, true
	}
	r.mu.Unlock()
	if changed {
		r.forceDirty()
	}
}

// SetECHFront records the ECH front the flow went through
// (Meta.ECHFront); reported by the next flow_update. It does not touch the
// domain.
func (r *Record) SetECHFront(name string) {
	r.setString(name, func(m *Meta) *string { return &m.ECHFront })
}

// SetSNIOuter records the outer server_name of a ClientHello with ECH
// (Meta.SNIOuter); reported by the next flow_update. It does not touch the
// domain.
func (r *Record) SetSNIOuter(name string) {
	r.setString(name, func(m *Meta) *string { return &m.SNIOuter })
}

// SetDNSName records the name of the IP->name cache for the destination
// (Meta.DNSName) and makes it the domain, with source dns, if the flow has
// no name yet (ADR-075). Reported by the next flow_update.
func (r *Record) SetDNSName(name string) {
	if r == nil || name == "" {
		return
	}
	r.mu.Lock()
	changed := false
	if !r.closed && r.meta.DNSName != name {
		r.meta.DNSName, r.metaDelta.DNSName = name, name
		changed = true
	}
	if !r.closed && r.meta.DomainSrc == "" {
		r.meta.Domain, r.meta.DomainSrc = name, DomainDNS
		r.metaDelta.Domain, r.metaDelta.DomainSrc = name, DomainDNS
		changed = true
	}
	r.mu.Unlock()
	if changed {
		r.forceDirty()
	}
}

// setString sets the metadata string selected by field to v (not empty);
// reported by the next flow_update.
func (r *Record) setString(v string, field func(*Meta) *string) {
	if r == nil || v == "" {
		return
	}
	r.mu.Lock()
	changed := !r.closed && *field(&r.meta) != v
	if changed {
		*field(&r.meta) = v
		*field(&r.metaDelta) = v
	}
	r.mu.Unlock()
	if changed {
		r.forceDirty()
	}
}

// Meta returns a copy of the current metadata.
func (r *Record) Meta() Meta {
	if r == nil {
		return Meta{}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.meta
}

// forceDirty marks the record dirty after a metadata change: unlike byte
// counts, a metadata change must be reported even if no byte follows.
func (r *Record) forceDirty() {
	if r.dirty.CompareAndSwap(false, true) {
		r.t.addDirty(r)
	}
}

// Close ends the flow with reason (err is the dial error class, only with
// ReasonDialFailed) and emits flow_close with the final counters. Only the
// first call has an effect; it returns false for the others.
func (r *Record) Close(reason Reason, err string) bool {
	if r == nil {
		return false
	}
	return r.t.close(r, reason, err)
}

// Closed reports whether the flow has been closed.
func (r *Record) Closed() bool {
	if r == nil {
		return true
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.closed
}
