// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"encoding/json"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

// evRecorder collects the dns events of an observer.
type evRecorder struct {
	mu  sync.Mutex
	evs []Event
}

func (r *evRecorder) emit(ev *Event) {
	r.mu.Lock()
	r.evs = append(r.evs, *ev)
	r.mu.Unlock()
}

func (r *evRecorder) events() []Event {
	r.mu.Lock()
	defer r.mu.Unlock()
	return slices.Clone(r.evs)
}

func newTestObserver(clk *fakeClock, fronts ...string) (*Observer, *evRecorder) {
	rec := &evRecorder{}
	return NewObserver(ObserverConfig{
		Cache: NewCache(0, clk.now), ECHNames: NewECHNames(0, clk.now), Fronts: NewFronts(fronts),
		Emit: rec.emit, Now: clk.now,
	}), rec
}

var (
	ip1 = netip.MustParseAddr("192.0.2.1")
	ip2 = netip.MustParseAddr("192.0.2.2")
	ip6 = netip.MustParseAddr("2001:db8::1")
)

// TestParseMessage: the question, the addresses and CNAME targets of the
// answer section in order (at most 16), the smallest TTL, the ECH public
// names of the HTTPS and SVCB records except the name asked (finding 44,
// ADR-081: the owner of the record is kept, see TestParseMessageCNAMEChain).
func TestParseMessage(t *testing.T) {
	q := dnsfake.Query(1, "WWW.Example.ORG.", dnsmessage.TypeA)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.CNAME("www.example.org.", 300, "edge.Cdn.example."),
		dnsfake.A("edge.cdn.example.", 20, ip1),
		dnsfake.AAAA("edge.cdn.example.", 40, ip6),
		dnsfake.HTTPS("edge.cdn.example.", 120, dnsfake.ECHConfigList(cfg("cover.example"), cfg("edge.cdn.example"), cfg("www.example.org"))),
	}, []dnsmessage.Resource{dnsfake.SVCB("_dns.example.org.", 60, dnsfake.ECHConfigList(cfg("svcb.example")))})
	var s summary
	if !parseMessage(resp, &s) {
		t.Fatal("not parsed")
	}
	if !s.hasQuestion || s.qname != "www.example.org" || s.qtype != dnsmessage.TypeA || s.rcode != 0 || s.truncated {
		t.Errorf("question %+v", s)
	}
	if want := []string{"edge.cdn.example", "192.0.2.1", "2001:db8::1"}; !slices.Equal(s.answers, want) {
		t.Errorf("answers %q, want %q", s.answers, want)
	}
	if !s.hasTTL || s.ttl != 20 {
		t.Errorf("ttl %d (%v), want 20", s.ttl, s.hasTTL)
	}
	if want := []addrTTL{{ip1, 20}, {ip6, 40}}; !slices.Equal(s.addrs, want) {
		t.Errorf("addrs %v", s.addrs)
	}
	if want := []nameTTL{{"cover.example", 120}, {"edge.cdn.example", 120}, {"svcb.example", 60}}; !slices.Equal(s.ech, want) {
		t.Errorf("ech %v, want %v", s.ech, want)
	}

	// At most 16 answers, at most 32 addresses for the cache.
	var many []dnsmessage.Resource
	for i := range 40 {
		many = append(many, dnsfake.A("www.example.org.", 60, netip.AddrFrom4([4]byte{198, 51, 100, byte(i)})))
	}
	s = summary{}
	parseMessage(dnsfake.Reply(q, many, nil), &s)
	if len(s.answers) != MaxEventAnswers || len(s.addrs) != maxCacheAddrs {
		t.Errorf("%d answers, %d addrs", len(s.answers), len(s.addrs))
	}

	// No question, empty answer, TC, other rcode.
	s = summary{}
	if !parseMessage(dnsfake.WithTC(dnsfake.WithRCode(dnsfake.Reply(q, nil, nil), 3)), &s) || s.rcode != 3 || !s.truncated || s.hasTTL || s.answers != nil {
		t.Errorf("NXDOMAIN with TC: %+v", s)
	}
	s = summary{}
	if !parseMessage(q[:12], &s) || s.hasQuestion {
		t.Errorf("header only: %+v", s)
	}
	if parseMessage(q[:11], &s) {
		t.Error("short header parsed")
	}
}

// TestParseMessageCNAMEChain: www.example.com is a CNAME of example.com,
// whose HTTPS record has the public name example.com. The public name is
// the owner of the record but not the name asked: it is a front for
// www.example.com and is learnt (ADR-081). The name asked is never learnt.
func TestParseMessageCNAMEChain(t *testing.T) {
	q := dnsfake.Query(1, "www.example.com.", dnsmessage.TypeHTTPS)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.CNAME("www.example.com.", 300, "example.com."),
		dnsfake.HTTPS("example.com.", 120, dnsfake.ECHConfigList(cfg("example.com"), cfg("www.example.com"))),
	}, nil)
	var s summary
	if !parseMessage(resp, &s) {
		t.Fatal("not parsed")
	}
	if want := []nameTTL{{"example.com", 120}}; !slices.Equal(s.ech, want) {
		t.Errorf("ech %v, want %v", s.ech, want)
	}
	o, rec := newTestObserver(newFakeClock())
	p := o.Passive(7, 10123)
	p.Query(q)
	p.Response(resp)
	if o.Front("example.com") != FrontLearned || o.Front("www.example.com") != FrontNone {
		t.Errorf("fronts: example.com %v, www.example.com %v", o.Front("example.com"), o.Front("www.example.com"))
	}
	if evs := rec.events(); len(evs) != 1 || !slices.Equal(evs[0].ECH, []string{"example.com"}) {
		t.Errorf("events %+v", evs)
	}
}

func TestTypeName(t *testing.T) {
	for typ, want := range map[dnsmessage.Type]string{
		dnsmessage.TypeA: "A", dnsmessage.TypeAAAA: "AAAA", dnsmessage.TypeHTTPS: "HTTPS",
		dnsmessage.TypeSVCB: "SVCB", dnsmessage.TypeALL: "ANY", 65280: "TYPE65280", 0: "TYPE0",
	} {
		if got := typeName(typ); got != want {
			t.Errorf("typeName(%d) = %q, want %q", typ, got, want)
		}
	}
}

// TestObserverResponse: the cache keeps the name asked (not the CNAME
// target) for every address of a NOERROR answer; the run set learns the
// public names; the event carries answers, ech, ttl and origin resolver.
// An NXDOMAIN is an event of the resolver that caches nothing; a response
// without a question is counted as malformed once, without an event.
func TestObserverResponse(t *testing.T) {
	clk := newFakeClock()
	o, rec := newTestObserver(clk)
	q := dnsfake.Query(7, "www.example.org.", dnsmessage.TypeA)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.CNAME("www.example.org.", 300, "edge.cdn.example."),
		dnsfake.A("edge.cdn.example.", 30, ip1),
		dnsfake.A("edge.cdn.example.", 30, ip2),
	}, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, dnsfake.ECHConfigList(cfg("cover.example")))})
	if !o.response(resp, q, answerInfo{via: ViaFake, upstream: UpstreamDoT, uid: 1051, ms: 12 * time.Millisecond, hasMs: true}, false) {
		t.Fatal("response not examined")
	}
	if o.Lookup(ip1) != "www.example.org" || o.Lookup(ip2) != "www.example.org" || o.CacheLen() != 2 {
		t.Errorf("cache: %q %q, %d entries", o.Lookup(ip1), o.Lookup(ip2), o.CacheLen())
	}
	if o.Front("cover.example") != FrontLearned || o.ECHNamesLen() != 1 {
		t.Error("public name not learnt")
	}
	want := Event{Ts: clk.now().UnixMilli(), QName: "www.example.org", QType: "A",
		Answers: []string{"edge.cdn.example", "192.0.2.1", "192.0.2.2"}, ECH: []string{"cover.example"},
		TTL: 30, HasTTL: true, UID: 1051, Via: ViaFake, Upstream: UpstreamDoT, Origin: OriginResolver, Ms: 12, HasMs: true}
	if evs := rec.events(); len(evs) != 1 || !eventEqual(evs[0], want) {
		t.Fatalf("events %+v\nwant %+v", evs, want)
	}

	// NXDOMAIN: an event, nothing cached.
	nx := dnsfake.WithRCode(dnsfake.Reply(dnsfake.Query(8, "gone.example.", dnsmessage.TypeAAAA), []dnsmessage.Resource{dnsfake.AAAA("gone.example.", 60, ip6)}, nil), 3)
	o.response(nx, nil, answerInfo{via: ViaFake, upstream: UpstreamNetwork}, false)
	if o.Lookup(ip6) != "" {
		t.Error("NXDOMAIN cached")
	}
	if evs := rec.events(); len(evs) != 2 || evs[1].RCode != 3 || evs[1].Origin != OriginResolver || evs[1].QType != "AAAA" || evs[1].HasMs {
		t.Errorf("NXDOMAIN event %+v", evs[len(evs)-1])
	}

	// A question that is not a host name (an IP literal): an event,
	// nothing cached.
	odd := dnsfake.Reply(dnsfake.Query(9, "198.51.100.7.", dnsmessage.TypeA), []dnsmessage.Resource{dnsfake.A("198.51.100.7.", 60, ip2)}, nil)
	o.response(odd, nil, answerInfo{via: ViaFake}, false)
	if o.Lookup(ip2) != "www.example.org" {
		t.Error("an invalid name replaced a cache entry")
	}

	// No question in the response: from the query; without query,
	// malformed (counted once).
	bare := dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("x.example.", 60, ip1)}, nil)
	noQ := slices.Clone(bare[:12])
	noQ[5] = 0 // QDCOUNT 0
	if !o.response(noQ, q, answerInfo{via: ViaFake}, false) || len(rec.events()) != 4 {
		t.Error("question of the query not used")
	}
	if o.response(noQ, nil, answerInfo{via: ViaFake}, false) || o.Malformed() != 1 {
		t.Errorf("malformed %d", o.Malformed())
	}
	if o.response([]byte{1, 2, 3}, q, answerInfo{via: ViaFake}, true) || o.Malformed() != 1 {
		t.Errorf("counted twice: %d", o.Malformed())
	}
	if len(rec.events()) != 4 {
		t.Errorf("%d events", len(rec.events()))
	}
}

func eventEqual(a, b Event) bool {
	return slices.Equal(a.Answers, b.Answers) && slices.Equal(a.ECH, b.ECH) && a.Ts == b.Ts && a.QName == b.QName &&
		a.QType == b.QType && a.RCode == b.RCode && a.TTL == b.TTL && a.HasTTL == b.HasTTL && a.UID == b.UID &&
		a.Via == b.Via && a.Upstream == b.Upstream && a.Origin == b.Origin && a.Ms == b.Ms && a.HasMs == b.HasMs &&
		a.FlowID == b.FlowID && a.HasFlowID == b.HasFlowID && a.Err == b.Err
}

// TestObserverEngineFailure: a SERVFAIL of the engine is an event with
// origin engine, rcode 2, the class of the failure and no upstream.
func TestObserverEngineFailure(t *testing.T) {
	clk := newFakeClock()
	o, rec := newTestObserver(clk)
	q := dnsfake.Query(3, "www.example.org.", dnsmessage.TypeHTTPS)
	o.engineFailure(q, ErrClassOverload, answerInfo{via: ViaFake, uid: -1, ms: -time.Millisecond, hasMs: true})
	o.engineFailure(q[:12], ErrClassNoServers, answerInfo{via: ViaFake})
	evs := rec.events()
	want := Event{Ts: clk.now().UnixMilli(), QName: "www.example.org", QType: "HTTPS", RCode: 2, UID: -1,
		Via: ViaFake, Origin: OriginEngine, HasMs: true, Err: ErrClassOverload}
	if len(evs) != 1 || !eventEqual(evs[0], want) {
		t.Errorf("events %+v\nwant %+v", evs, want)
	}
}

// TestObserverFronts: the three sources of fronts; the curated table also
// for a nil observer.
func TestObserverFronts(t *testing.T) {
	o, _ := newTestObserver(newFakeClock(), "config.example")
	o.ech.Add("run.example", 300)
	for name, want := range map[string]FrontKind{
		"cloudflare-ech.com": FrontCurated, "config.example": FrontLearned, "run.example": FrontLearned,
		"other.example": FrontNone, "": FrontNone,
	} {
		if got := o.Front(name); got != want {
			t.Errorf("Front(%q) = %v, want %v", name, got, want)
		}
	}
	var none *Observer
	if none.Front("cloudflare-ech.com") != FrontCurated || none.Front("config.example") != FrontNone ||
		none.Lookup(ip1) != "" || none.CacheLen() != 0 || none.Passive(1, 2) != nil {
		t.Error("nil observer")
	}
}

// TestPassiveFlow: a response observed on a UDP/53 flow gives an event
// with via passive, the flow, its uid and the latency from the matching
// query; datagrams that are not responses are ignored; after 8
// malformed responses in a row the flow is no longer observed.
func TestPassiveFlow(t *testing.T) {
	clk := newFakeClock()
	o, rec := newTestObserver(clk)
	p := o.Passive(42, 10123)
	q := dnsfake.Query(0x5151, "www.example.org.", dnsmessage.TypeA)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, ip1)}, nil)
	p.Query(q)
	p.Response(q) // a query from the server side: ignored
	p.Response(resp)
	p.Response(resp) // no pending query left: no latency
	evs := rec.events()
	if len(evs) != 2 || o.PassiveResponses() != 2 || o.Lookup(ip1) != "www.example.org" {
		t.Fatalf("events %+v, passive %d", evs, o.PassiveResponses())
	}
	if e := evs[0]; e.Via != ViaPassive || e.FlowID != 42 || !e.HasFlowID || e.UID != 10123 || !e.HasMs || e.Upstream != "" || e.Origin != OriginResolver {
		t.Errorf("event %+v", e)
	}
	if evs[1].HasMs {
		t.Error("latency without a query")
	}

	junk := make([]byte, 40)
	junk[2] = 0x80
	for range maxPassiveMalformed {
		p.Response(junk)
	}
	if o.Malformed() != maxPassiveMalformed {
		t.Errorf("malformed %d", o.Malformed())
	}
	p.Response(resp)
	p.Query(q)
	if len(rec.events()) != 2 || o.PassiveResponses() != 2+maxPassiveMalformed {
		t.Error("flow still observed after the malformed responses")
	}

	// A good response resets the count.
	p2 := o.Passive(43, -1)
	for range maxPassiveMalformed - 1 {
		p2.Response(junk)
	}
	p2.Response(resp)
	p2.Response(junk)
	p2.Response(resp)
	if n := len(rec.events()); n != 4 {
		t.Errorf("%d events, want 4", n)
	}
	var nilFlow *PassiveFlow
	nilFlow.Query(q)
	nilFlow.Response(resp)
}

// TestEventJSON: the dns event of docs/ENGINE_API.md, keys in order,
// optional keys omitted, strings escaped.
func TestEventJSON(t *testing.T) {
	for _, tc := range []struct {
		name string
		ev   Event
		want string
	}{
		{"fake", Event{Ts: 1, QName: "www.example.org", QType: "A", Answers: []string{"edge.cdn.example", "192.0.2.1"},
			ECH: []string{"cover.example"}, TTL: 30, HasTTL: true, UID: 1051, Via: ViaFake, Upstream: UpstreamDoT,
			Origin: OriginResolver, Ms: 12, HasMs: true},
			`{"t":"dns","ts":1,"qname":"www.example.org","qtype":"A","rcode":0,"answers":["edge.cdn.example","192.0.2.1"],"ech":["cover.example"],"ttl":30,"uid":1051,"via":"fake","upstream":"dot","origin":"resolver","ms":12}`},
		{"engine", Event{Ts: 2, QName: "x.example", QType: "HTTPS", RCode: 2, UID: -1, Via: ViaFake, Origin: OriginEngine,
			HasMs: true, Err: ErrClassOverload},
			`{"t":"dns","ts":2,"qname":"x.example","qtype":"HTTPS","rcode":2,"answers":[],"uid":-1,"via":"fake","origin":"engine","ms":0,"err":"overload"}`},
		{"passive", Event{Ts: 3, QName: "a\"b\x01", QType: "TYPE65280", RCode: 3, UID: 10123, Via: ViaPassive,
			Origin: OriginResolver, FlowID: 42, HasFlowID: true},
			`{"t":"dns","ts":3,"qname":"a\"b\u0001","qtype":"TYPE65280","rcode":3,"answers":[],"uid":10123,"via":"passive","origin":"resolver","flowId":42}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got := string(tc.ev.AppendJSON(nil))
			if got != tc.want {
				t.Errorf("got  %s\nwant %s", got, tc.want)
			}
			if !json.Valid([]byte(got)) {
				t.Error("invalid JSON")
			}
		})
	}
}

// FuzzParseDNS: parseMessage, scanECHNames, queryQuestion, isTruncated,
// servFail and the observer never panic on any input; the limits hold;
// a SERVFAIL answers the ID of the query (finding 31 of docs/plans/M1.md
// §13).
func FuzzParseDNS(f *testing.F) {
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeHTTPS)
	f.Add(q)
	f.Add(dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.CNAME("www.example.org.", 300, "edge.cdn.example."),
		dnsfake.A("edge.cdn.example.", 30, ip1), dnsfake.AAAA("edge.cdn.example.", 30, ip6),
		dnsfake.HTTPS("edge.cdn.example.", 120, dnsfake.ECHConfigList(cfg("cover.example"), cfg("b.example"))),
	}, []dnsmessage.Resource{dnsfake.SVCB("_dns.example.org.", 60, dnsfake.ECHConfigList(cfg("svcb.example")))}))
	f.Add(dnsfake.WithTC(dnsfake.WithRCode(dnsfake.Reply(q, nil, nil), 3)))
	f.Add(q[:12])
	f.Add([]byte{})
	o, _ := newTestObserver(newFakeClock())
	f.Fuzz(func(t *testing.T, b []byte) {
		var s summary
		parseMessage(b, &s)
		if len(s.answers) > MaxEventAnswers || len(s.addrs) > maxCacheAddrs || len(s.ech) > maxNamesPerMessage {
			t.Fatalf("limits: %d answers, %d addrs, %d ech", len(s.answers), len(s.addrs), len(s.ech))
		}
		for _, n := range s.ech {
			if n.name == s.qname || strings.ContainsAny(n.name, "ABCDEFGHIJKLMNOPQRSTUVWXYZ") {
				t.Fatalf("ech name %q", n.name)
			}
		}
		n := 0
		scanECHNames(b, func(string, uint32) { n++ })
		if n > maxNamesPerMessage {
			t.Fatalf("%d names", n)
		}
		queryQuestion(b)
		isTruncated(b)
		if len(b) >= headerLen {
			if r := servFail(b); len(r) < headerLen || r[0] != b[0] || r[1] != b[1] || r[3]&0x0f != 2 {
				t.Fatalf("servFail % x", r)
			}
		}
		o.response(b, b, answerInfo{via: ViaFake}, false)
		o.Passive(1, 1).Response(b)
		if o.CacheLen() > DefaultCacheEntries || o.ECHNamesLen() > DefaultMaxECHNames {
			t.Fatal("observer limits")
		}
	})
}

func BenchmarkObserverResponse(b *testing.B) {
	o, _ := newTestObserver(newFakeClock())
	o.emit = func(*Event) {}
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.CNAME("www.example.org.", 300, "edge.cdn.example."),
		dnsfake.A("edge.cdn.example.", 30, ip1), dnsfake.A("edge.cdn.example.", 30, ip2),
	}, nil)
	b.ReportAllocs()
	for b.Loop() {
		o.response(resp, q, answerInfo{via: ViaFake}, false)
	}
}
