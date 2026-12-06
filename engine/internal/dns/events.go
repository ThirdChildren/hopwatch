// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"strconv"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// Values of Event.Via.
const (
	// ViaFake: a query to the fake DNS (usually from netd).
	ViaFake = "fake"
	// ViaPassive: a response observed on a UDP/53 flow of an app towards
	// another server.
	ViaPassive = "passive"
)

// Values of Event.Origin (ADR-051). "block" is reserved for M5.
const (
	// OriginResolver: the response of a resolver, forwarded or observed
	// (an NXDOMAIN of a filtering resolver included).
	OriginResolver = "resolver"
	// OriginEngine: a SERVFAIL built by the engine (Event.Err tells why).
	OriginEngine = "engine"
)

// Classes of Event.Err for a SERVFAIL built by the engine, besides the DoT
// classes (ErrClassTLSVerify ... ErrClassOther, also used for the clear
// text servers). They never carry an address or a name.
const (
	// ErrClassOverload: more than MaxInFlight queries in flight
	// (Stats.dnsOverload).
	ErrClassOverload = "overload"
	// ErrClassNoServers: dnsUpstream "network" without dnsServers.
	ErrClassNoServers = "no_servers"
)

// MaxEventAnswers bounds Event.Answers.
const MaxEventAnswers = 16

// Event is a dns event (docs/ENGINE_API.md): one per response, forwarded
// or built by the fake DNS, or observed on a UDP/53 flow.
type Event struct {
	// Ts is in ms since the Unix epoch (UTC).
	Ts int64
	// QName is the name asked (lower case, no trailing dot), QType its
	// type ("A", "AAAA", "HTTPS", ... or "TYPE<n>").
	QName, QType string
	// RCode is the response code of the header.
	RCode int
	// Answers are the addresses (A, AAAA) and the CNAME targets of the
	// answer section, in order, at most MaxEventAnswers.
	Answers []string
	// ECH are the ECH public names of the HTTPS and SVCB records, at most
	// maxNamesPerMessage; omitted when empty.
	ECH []string
	// TTL is the smallest TTL of the answer section (HasTTL false if the
	// section is empty).
	TTL    uint32
	HasTTL bool
	// UID is the owner of the query socket (OwnerUID) or of the flow, -1
	// if unknown.
	UID int32
	// Via is ViaFake or ViaPassive.
	Via string
	// Upstream is set with ViaFake: with OriginResolver UpstreamDoT,
	// UpstreamNetwork or UpstreamFallback; with OriginEngine the path the
	// error comes from, UpstreamDoT or UpstreamNetwork (none for overload,
	// ADR-086).
	Upstream string
	// Origin is OriginResolver or OriginEngine.
	Origin string
	// Ms is the latency of the response (HasMs false if unknown): for the
	// fake DNS from the query to the answer written to the app, failover
	// to other servers included.
	Ms    int64
	HasMs bool
	// FlowID is the flow of a passive observation (HasFlowID).
	FlowID    uint32
	HasFlowID bool
	// Err is the class of the failure, with OriginEngine only.
	Err string
}

// AppendJSON appends the JSON object of the event to b.
func (e *Event) AppendJSON(b []byte) []byte {
	b = append(b, `{"t":"dns","ts":`...)
	b = strconv.AppendInt(b, e.Ts, 10)
	b = append(b, `,"qname":`...)
	b = flow.AppendJSONString(b, e.QName)
	b = append(b, `,"qtype":`...)
	b = flow.AppendJSONString(b, e.QType)
	b = append(b, `,"rcode":`...)
	b = strconv.AppendInt(b, int64(e.RCode), 10)
	b = append(b, `,"answers":`...)
	b = appendStrings(b, e.Answers)
	if len(e.ECH) > 0 {
		b = append(b, `,"ech":`...)
		b = appendStrings(b, e.ECH)
	}
	if e.HasTTL {
		b = append(b, `,"ttl":`...)
		b = strconv.AppendUint(b, uint64(e.TTL), 10)
	}
	b = append(b, `,"uid":`...)
	b = strconv.AppendInt(b, int64(e.UID), 10)
	b = append(b, `,"via":`...)
	b = flow.AppendJSONString(b, e.Via)
	if e.Upstream != "" {
		b = append(b, `,"upstream":`...)
		b = flow.AppendJSONString(b, e.Upstream)
	}
	b = append(b, `,"origin":`...)
	b = flow.AppendJSONString(b, e.Origin)
	if e.HasMs {
		b = append(b, `,"ms":`...)
		b = strconv.AppendInt(b, e.Ms, 10)
	}
	if e.HasFlowID {
		b = append(b, `,"flowId":`...)
		b = strconv.AppendUint(b, uint64(e.FlowID), 10)
	}
	if e.Err != "" {
		b = append(b, `,"err":`...)
		b = flow.AppendJSONString(b, e.Err)
	}
	return append(b, '}')
}

func appendStrings(b []byte, list []string) []byte {
	b = append(b, '[')
	for i, s := range list {
		if i > 0 {
			b = append(b, ',')
		}
		b = flow.AppendJSONString(b, s)
	}
	return append(b, ']')
}
