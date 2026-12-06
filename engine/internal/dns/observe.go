// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"fmt"
	"log/slog"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
)

// The observer of the DNS responses (M1-P5b): the responses of the fake DNS
// (relay) and those seen on the UDP/53 flows of the apps towards other
// servers (passive, ADR-039 point 4) feed the IP->name cache and the set
// of ECH public names of the run, and produce the dns events. Nothing here
// delays a response: the relay and the UDP forwarder hand a response over
// only after writing it to the app.

// ObserverConfig configures an Observer. Nil fields disable their part.
type ObserverConfig struct {
	// Cache receives the addresses of the answers.
	Cache *Cache
	// ECHNames receives the ECH public names of the answers.
	ECHNames *ECHNames
	// Fronts are the curated and configured ECH fronts (nil: the curated
	// table only).
	Fronts *Fronts
	// Emit receives the dns events; it must not block. Nil: no events.
	Emit func(*Event)
	// Now is the wall clock of the event timestamps (time.Now if nil).
	Now func() time.Time
	// Logger is used for diagnostics (discarded if nil). No name or
	// address is ever logged above debug level.
	Logger *slog.Logger
	// OnPanic is called when a panic is recovered. Optional.
	OnPanic func(component string)
}

// Observer examines the DNS responses. Safe for concurrent use; the
// methods of a nil *Observer do nothing (lookups find nothing, the
// curated fronts are still known).
type Observer struct {
	cache   *Cache
	ech     *ECHNames
	fronts  *Fronts
	emit    func(*Event)
	now     func() time.Time
	log     *slog.Logger
	onPanic func(string)

	malformed atomic.Int64
	passive   atomic.Int64
}

// NewObserver returns an observer; it starts no goroutine.
func NewObserver(cfg ObserverConfig) *Observer {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.New(slog.DiscardHandler)
	}
	return &Observer{
		cache: cfg.Cache, ech: cfg.ECHNames, fronts: cfg.Fronts, emit: cfg.Emit,
		now: cfg.Now, log: cfg.Logger, onPanic: cfg.OnPanic,
	}
}

// FrontKind tells whether a name is a known ECH front, and from where.
type FrontKind uint8

// Kinds of ECH fronts (ADR-075 point 3).
const (
	// FrontNone: not a known front.
	FrontNone FrontKind = iota
	// FrontCurated: in the curated table of the engine.
	FrontCurated
	// FrontLearned: a public name learnt from DNS answers, in this run
	// (ECHNames) or in a previous one (echFronts of the configuration).
	FrontLearned
)

// Front reports whether name (validated, lower case) is a known ECH
// front. A hit in the set of the run makes the name its most recently
// used.
func (o *Observer) Front(name string) FrontKind {
	switch {
	case name == "":
		return FrontNone
	case (*Fronts)(nil).Curated(name):
		return FrontCurated
	case o == nil:
		return FrontNone
	case o.fronts.Configured(name), o.ech.Contains(name):
		return FrontLearned
	}
	return FrontNone
}

// Lookup returns the name of the IP->name cache for a, or "".
func (o *Observer) Lookup(a netip.Addr) string {
	if o == nil {
		return ""
	}
	return o.cache.Lookup(a)
}

// CacheLen returns the entries of the IP->name cache (Stats.dnsCacheEntries).
func (o *Observer) CacheLen() int {
	if o == nil {
		return 0
	}
	return o.cache.Len()
}

// ECHNamesLen returns the public names learnt in the run
// (Stats.echPublicNames).
func (o *Observer) ECHNamesLen() int {
	if o == nil {
		return 0
	}
	return o.ech.Len()
}

// Malformed returns the exchanges without a question that can be parsed
// (Stats.dnsMalformed): queries to the fake DNS, and responses, forwarded
// or observed, that produce no event. An exchange counts once.
func (o *Observer) Malformed() int64 {
	if o == nil {
		return 0
	}
	return o.malformed.Load()
}

// PassiveResponses returns the responses observed on the UDP/53 flows of
// the apps (Stats.dnsPassive).
func (o *Observer) PassiveResponses() int64 {
	if o == nil {
		return 0
	}
	return o.passive.Load()
}

func (o *Observer) countMalformed() {
	if o != nil {
		o.malformed.Add(1)
	}
}

// answerInfo describes how a response was obtained.
type answerInfo struct {
	via      string
	upstream string
	uid      int32
	flowID   uint32
	hasFlow  bool
	ms       time.Duration
	hasMs    bool
	// at is the time of the event, taken when the response was written
	// to the app (zero: when the event is emitted).
	at time.Time
}

// stamp returns the wall clock of the events (zero for a nil observer).
func (o *Observer) stamp() time.Time {
	if o == nil {
		return time.Time{}
	}
	return o.now()
}

// response examines a response and emits its dns event at once (learn,
// then emitResponse). It returns false for a response without a question
// that parses (no event). Only a response of the fake DNS (info.via
// ViaFake) is trusted over the passive answers in the cache: any other
// via, unset included, is learnt as passive (finding 57).
func (o *Observer) response(resp, query []byte, info answerInfo, counted bool) bool {
	s, ok := o.learn(resp, query, info.via != ViaFake, counted)
	if ok {
		o.emitResponse(s, info)
	}
	return ok
}

// learn examines a response: its addresses go to the cache (only for
// NOERROR and a question that is a valid host name, ADR-067 rules), its
// ECH public names to the set of the run. query, if not nil, supplies the
// question when the response has none. passive tells that the response
// was observed on the flow of an app towards its own DNS server: its
// addresses never rename the unexpired entries of the fake DNS
// (Cache.AddPassive, finding 57). counted tells that the exchange is already in
// Stats.dnsMalformed. It returns false for a response without a question
// that parses (it gets no event). A panic only ends the analysis.
func (o *Observer) learn(resp, query []byte, passive, counted bool) (s *summary, ok bool) {
	if o == nil {
		return nil, false
	}
	defer o.recover()
	s = &summary{}
	parsed := parseMessage(resp, s)
	if !s.hasQuestion && query != nil {
		s.qname, s.qtype, s.hasQuestion = queryQuestion(query)
	}
	if !parsed || !s.hasQuestion {
		if !counted {
			o.malformed.Add(1)
		}
		return nil, false
	}
	if s.rcode == 0 && o.cache != nil {
		if name, ok := sniff.HostName([]byte(s.qname)); ok {
			for _, a := range s.addrs {
				o.cache.add(a.a, cacheName{name: name, passive: passive}, a.ttl)
			}
		}
	}
	for _, n := range s.ech {
		o.ech.Add(n.name, n.ttl)
	}
	return s, true
}

// emitResponse emits the dns event of a response examined by learn.
func (o *Observer) emitResponse(s *summary, info answerInfo) {
	if o == nil || o.emit == nil || s == nil {
		return
	}
	defer o.recover()
	var ech []string
	if len(s.ech) > 0 {
		ech = make([]string, len(s.ech))
		for i, n := range s.ech {
			ech[i] = n.name
		}
	}
	ev := &Event{
		QName: s.qname, QType: typeName(s.qtype), RCode: s.rcode,
		Answers: s.answers, ECH: ech, TTL: s.ttl, HasTTL: s.hasTTL,
		Origin: OriginResolver,
	}
	o.fill(ev, info)
	o.emit(ev)
}

// engineFailure emits the event of a SERVFAIL built by the engine for
// query, with the class of the failure and, in info.upstream, the path it
// comes from (none for overload). A query without a question that parses
// gets no event (it is in Stats.dnsMalformed).
func (o *Observer) engineFailure(query []byte, class string, info answerInfo) {
	if o == nil || o.emit == nil {
		return
	}
	defer o.recover()
	name, typ, ok := queryQuestion(query)
	if !ok {
		return
	}
	ev := &Event{
		QName: name, QType: typeName(typ), RCode: 2,
		Origin: OriginEngine, Err: class,
	}
	o.fill(ev, info)
	o.emit(ev)
}

// fill sets the fields of ev that come from info; the time is info.at, or
// now if it is not set.
func (o *Observer) fill(ev *Event, i answerInfo) {
	at := i.at
	if at.IsZero() {
		at = o.now()
	}
	ev.Ts = at.UnixMilli()
	ev.UID, ev.Via, ev.Upstream = i.uid, i.via, i.upstream
	if i.hasMs {
		ev.Ms, ev.HasMs = max(i.ms.Milliseconds(), 0), true
	}
	if i.hasFlow {
		ev.FlowID, ev.HasFlowID = i.flowID, true
	}
}

func (o *Observer) recover() {
	if p := recover(); p != nil {
		o.log.Error("recovered panic in dns observer", "component", "dns-observe")
		o.log.Debug("panic value", "component", "dns-observe", "value", fmt.Sprint(p))
		if o.onPanic != nil {
			o.onPanic("dns-observe")
		}
	}
}

// maxPendingQueries bounds the queries of a passive flow waiting for
// their response (only to measure the latency).
const maxPendingQueries = 8

// maxPassiveMalformed is the number of datagrams in a row with the QR bit
// that are not DNS responses after which a passive flow is no longer
// observed: something else runs on port 53 (a VPN, QUIC), and parsing
// each of its datagrams would only cost CPU.
const maxPassiveMalformed = 8

// PassiveFlow observes one UDP flow of an app towards port 53 of a server
// other than the fake DNS (ADR-039 point 4). Safe for concurrent use (the
// two directions of the flow); a nil *PassiveFlow does nothing.
type PassiveFlow struct {
	o      *Observer
	flowID uint32
	uid    int32

	off atomic.Bool  // too many malformed responses
	bad atomic.Int32 // malformed responses in a row

	mu      sync.Mutex
	pending [maxPendingQueries]pendingQuery
	next    int
}

type pendingQuery struct {
	id  uint16
	at  time.Time
	set bool
}

// Passive returns the observer of the flow flowID owned by uid, nil if o
// is nil.
func (o *Observer) Passive(flowID uint32, uid int32) *PassiveFlow {
	if o == nil {
		return nil
	}
	return &PassiveFlow{o: o, flowID: flowID, uid: uid}
}

// Query notes a datagram sent by the app (after it was forwarded): a
// query starts the latency of its response.
func (p *PassiveFlow) Query(b []byte) {
	if p == nil || p.off.Load() || !isQuery(b) {
		return
	}
	now := time.Now()
	p.mu.Lock()
	p.pending[p.next] = pendingQuery{id: msgID(b), at: now, set: true}
	p.next = (p.next + 1) % maxPendingQueries
	p.mu.Unlock()
}

// Response examines a datagram received from the server, after it was
// forwarded to the app. Datagrams without the QR bit are ignored; after
// maxPassiveMalformed in a row that are not DNS responses the flow is no
// longer observed.
func (p *PassiveFlow) Response(b []byte) {
	if p == nil || p.off.Load() || len(b) < headerLen || b[2]&0x80 == 0 {
		return
	}
	info := answerInfo{via: ViaPassive, uid: p.uid, flowID: p.flowID, hasFlow: true}
	id := msgID(b)
	p.mu.Lock()
	for i := range p.pending {
		if q := &p.pending[i]; q.set && q.id == id {
			info.ms, info.hasMs = time.Since(q.at), true
			q.set = false
			break
		}
	}
	p.mu.Unlock()
	p.o.passive.Add(1)
	if p.o.response(b, nil, info, false) {
		p.bad.Store(0)
	} else if p.bad.Add(1) >= maxPassiveMalformed {
		p.off.Store(true)
	}
}
