// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"encoding/json"
	"runtime/metrics"

	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
	"github.com/ThirdChildren/hopwatch/engine/internal/stack"
)

// Stats is the snapshot returned by mobile.Stats as JSON (docs/ENGINE_API.md).
// Later API levels may add fields but never remove or rename existing ones.
type Stats struct {
	UptimeMs          int64 `json:"uptimeMs"`
	TCPActive         int64 `json:"tcpActive"`
	UDPActive         int64 `json:"udpActive"`
	TCPOpened         int64 `json:"tcpOpened"`
	UDPOpened         int64 `json:"udpOpened"`
	BytesUp           int64 `json:"bytesUp"`
	BytesDown         int64 `json:"bytesDown"`
	DialErrors        int64 `json:"dialErrors"`
	ProtectErrors     int64 `json:"protectErrors"`
	UDPDropped        int64 `json:"udpDropped"`
	NonUnicastDropped int64 `json:"nonUnicastDropped"`

	// Added in M1-P2, compatible with api.1.
	DialErrorsV4   int64        `json:"dialErrorsV4"`
	DialErrorsV6   int64        `json:"dialErrorsV6"`
	DialErrorsBy   DialErrorsBy `json:"dialErrorsBy"`
	NetworkChanges int64        `json:"networkChanges"`
	Goroutines     int64        `json:"goroutines"`
	GoHeapBytes    int64        `json:"goHeapBytes"`

	// Added in M1-P3 (api.2).
	// FlowsOpened counts the flows reported with flow_open, failed dials
	// included; UIDUnknown those with UID -1; EventsDropped the events
	// discarded because the queue was full (it must stay 0).
	FlowsOpened   int64 `json:"flowsOpened"`
	UIDUnknown    int64 `json:"uidUnknown"`
	EventsDropped int64 `json:"eventsDropped"`

	// Added in M1-P5a (api.2). DNSQueries counts the queries received by
	// the fake DNS; DNSFailures those answered with a SERVFAIL built by the
	// engine (no server answered, or too many queries in flight);
	// DNSRejected the TCP connections reset and the UDP datagrams dropped
	// towards the fake DNS on ports other than 53 (853 included), and the
	// TCP connections to port 53 beyond 64 at a time;
	// ECHPublicNames the ECH public names known (ADR-066).
	DNSQueries     int64 `json:"dnsQueries"`
	DNSFailures    int64 `json:"dnsFailures"`
	DNSRejected    int64 `json:"dnsRejected"`
	ECHPublicNames int64 `json:"echPublicNames"`
	// UDPFailedDropped counts the datagrams dropped without a new dial
	// because the last dial of their 5-tuple failed and its retry time has
	// not come yet (one failed flow per 5-tuple, ADR-071).
	UDPFailedDropped int64 `json:"udpFailedDropped"`
	// UDPNegEntries is the number of UDP 5-tuples whose last dial failed
	// and that are waiting for their retry time (at most 1024).
	UDPNegEntries int64 `json:"udpNegEntries"`

	// Added in M1-P5c (api.2), DNS over TLS (ADR-051). DoTState is off,
	// idle, ok or failing (off also without the fake DNS); DoTQueries
	// counts the queries forwarded over DoT, DoTFailures those that failed
	// on every address of the resolver, DoTHandshakes the TLS handshakes
	// completed, DNSFallbacks the queries sent in clear text after a DoT
	// failure (dnsFallback "network").
	DoTState      string `json:"dotState"`
	DoTQueries    int64  `json:"dotQueries"`
	DoTFailures   int64  `json:"dotFailures"`
	DoTHandshakes int64  `json:"dotHandshakes"`
	DNSFallbacks  int64  `json:"dnsFallbacks"`

	// Added in M1-P5b (api.2). DNSCacheEntries is the size of the IP->name
	// cache (at most 16384); DNSOverload counts the queries of the fake
	// DNS answered with SERVFAIL at once because 64 were in flight (a part
	// of DNSFailures); DNSMalformed the exchanges without a question that
	// can be parsed (queries to the fake DNS, relayed all the same, and
	// responses, forwarded or observed, that produce no dns event), each
	// once; DNSPassive the responses observed on the UDP/53 flows of the
	// apps towards other servers. ECHPublicNames now also counts the names
	// of the passive responses, with the fake DNS off too.
	DNSCacheEntries int64 `json:"dnsCacheEntries"`
	DNSOverload     int64 `json:"dnsOverload"`
	DNSMalformed    int64 `json:"dnsMalformed"`
	DNSPassive      int64 `json:"dnsPassive"`

	// Added in M1-P6 (api.2): which GeoIP databases are loaded in the
	// process registry, also while the engine is stopped.
	Geo GeoLoaded `json:"geo"`
}

// GeoLoaded tells which databases of the process registry are loaded.
type GeoLoaded struct {
	Country bool `json:"country"`
	ASN     bool `json:"asn"`
}

// DialErrorsBy splits Stats.DialErrors by cause; the fields add up to it.
type DialErrorsBy struct {
	Refused     int64 `json:"refused"`
	Timeout     int64 `json:"timeout"`
	Unreachable int64 `json:"unreachable"`
	Permission  int64 `json:"permission"`
	Other       int64 `json:"other"`
}

// StoppedStats is the snapshot of a stopped engine: every counter is zero,
// dotState is off, geo reflects the process registry.
func StoppedStats() Stats {
	return Stats{DoTState: "off", Geo: geoLoaded(geo.Default())}
}

// JSON encodes the snapshot (an empty dotState as off). Stats only holds
// integers and strings, so encoding cannot fail; the fallback keeps the
// result valid JSON regardless.
func (s Stats) JSON() string {
	if s.DoTState == "" {
		s.DoTState = "off"
	}
	b, err := json.Marshal(s)
	if err != nil {
		return "{}"
	}
	return string(b)
}

// Runtime metrics read by Stats. runtime/metrics does not stop the world,
// unlike runtime.ReadMemStats.
const (
	metricGoroutines = "/sched/goroutines:goroutines"
	// Bytes of heap memory occupied by objects, live or not yet swept: the
	// equivalent of MemStats.HeapAlloc.
	metricHeapObjects = "/memory/classes/heap/objects:bytes"
)

// readRuntime returns the number of goroutines and the heap bytes of the
// process (every engine instance shares them; gomobile runs one).
func readRuntime() (goroutines, heapBytes int64) {
	samples := [2]metrics.Sample{{Name: metricGoroutines}, {Name: metricHeapObjects}}
	metrics.Read(samples[:])
	return metricInt(samples[0]), metricInt(samples[1])
}

// metricInt returns an integer metric, or 0 if the runtime does not
// support it (KindBad).
func metricInt(s metrics.Sample) int64 {
	if s.Value.Kind() != metrics.KindUint64 {
		return 0
	}
	v := s.Value.Uint64()
	if v > 1<<63-1 {
		return 1<<63 - 1
	}
	return int64(v)
}

// dialErrorsBy converts the per-class counters.
func dialErrorsBy(c *stack.Counters) DialErrorsBy {
	return DialErrorsBy{
		Refused:     c.DialErrorsBy[stack.DialRefused].Load(),
		Timeout:     c.DialErrorsBy[stack.DialTimeout].Load(),
		Unreachable: c.DialErrorsBy[stack.DialUnreachable].Load(),
		Permission:  c.DialErrorsBy[stack.DialPermission].Load(),
		Other:       c.DialErrorsBy[stack.DialOther].Load(),
	}
}
