// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"fmt"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

// openMeta returns the id and the meta of the flow_open of the last flow
// towards dst.
func openMeta(t *testing.T, rec *flowRecorder, dst netip.AddrPort) (uint32, flow.Meta) {
	t.Helper()
	var id uint32
	var m flow.Meta
	found := false
	for _, ev := range rec.ofKind(flow.KindOpen) {
		if ev.Dst == dst {
			id, m, found = ev.ID, ev.Meta, true
		}
	}
	if !found {
		t.Fatalf("no flow_open towards %v", dst)
	}
	return id, m
}

// TestFlowNameFromFakeDNS: after an answer of the fake DNS (a CNAME then
// the address), a TCP flow to that address opens with the name asked as
// domain (source dns) and dnsName; the answer is a dns event with the uid
// of the query socket.
func TestFlowNameFromFakeDNS(t *testing.T) {
	srv := startDNS(t, func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{
			dnsfake.CNAME("www.example.org.", 300, "edge.cdn.example."),
			dnsfake.A("edge.cdn.example.", 60, remoteV4),
		}, nil)
	})
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	if e.udpQuery(t, 53, dnsfake.Query(3, "WWW.example.org.", dnsmessage.TypeA), 3*time.Second) == nil {
		t.Fatal("no answer")
	}
	waitFor(t, "dns event", 3*time.Second, func() bool { return len(e.dnsEvs.events()) == 1 })
	if ev := e.dnsEvs.events()[0]; ev.QName != "www.example.org" || ev.UID != 1051 || ev.Via != dns.ViaFake ||
		ev.Origin != dns.OriginResolver || len(ev.Answers) != 2 {
		t.Errorf("dns event %+v", ev)
	}
	tcpSrv := echoTCP(t)
	dst := netip.AddrPortFrom(remoteV4, tcpSrv.Port())
	c, err := e.dialTCP(dst)
	if err != nil {
		t.Fatal(err)
	}
	echoOnce(t, c, []byte("hello"), 1)
	if _, m := openMeta(t, e.rec, dst); m.Domain != "www.example.org" || m.DomainSrc != flow.DomainDNS || m.DNSName != "www.example.org" {
		t.Errorf("flow_open meta %+v", m)
	}
}

// TestPassiveDNS: with the fake DNS off, the answer of another DNS server
// to a UDP/53 flow of an app is observed (ADR-039 point 4): a dns event
// with via passive, the flow and its uid; the cache names the next flows
// and the ECH public names of the answer become fronts. UDP to another
// port is not observed.
func TestPassiveDNS(t *testing.T) {
	other := netip.MustParseAddr("192.0.2.99")
	list := echList(t, "cover.example")
	srv := startDNS(t, func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{
			dnsfake.A("www.example.org.", 60, remoteV4),
		}, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, list)})
	})
	obs, evs := newObserver()
	d := newRecordingDialer(map[netip.Addr]netip.AddrPort{other: srv.AddrPort()})
	e, rec, _ := newFlowEnv(t, Config{Dialer: d, Names: obs}, 10*time.Millisecond)
	c, err := e.app.DialUDP(netip.AddrPortFrom(other, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write(dnsfake.Query(0x7777, "www.example.org.", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 2048)
	if _, err := c.Read(buf); err != nil {
		t.Fatalf("no answer: %v", err)
	}
	waitFor(t, "passive dns event", 3*time.Second, func() bool { return len(evs.events()) == 1 })
	id, _ := openMeta(t, rec, netip.AddrPortFrom(other, 53))
	ev := evs.events()[0]
	if ev.Via != dns.ViaPassive || !ev.HasFlowID || ev.FlowID != id || ev.UID != appUID || !ev.HasMs ||
		ev.Upstream != "" || ev.QName != "www.example.org" || len(ev.ECH) != 1 {
		t.Errorf("passive event %+v (flow %d)", ev, id)
	}
	if obs.PassiveResponses() != 1 || obs.Front("cover.example") != dns.FrontLearned {
		t.Errorf("passive %d, front %v", obs.PassiveResponses(), obs.Front("cover.example"))
	}

	tcpSrv := echoTCP(t)
	dst := netip.AddrPortFrom(remoteV4, tcpSrv.Port())
	tc, err := e.dialTCP(dst)
	if err != nil {
		t.Fatal(err)
	}
	echoOnce(t, tc, []byte("hello"), 1)
	if _, m := openMeta(t, rec, dst); m.Domain != "www.example.org" || m.DomainSrc != flow.DomainDNS || m.DNSName != "www.example.org" {
		t.Errorf("flow_open meta %+v", m)
	}

	echo := echoUDP(t)
	u, err := e.app.DialUDP(netip.AddrPortFrom(other, echo.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	if _, err := u.Write(dnsfake.Reply(dnsfake.Query(1, "x.example.", dnsmessage.TypeA), nil, nil)); err != nil {
		t.Fatal(err)
	}
	_ = u.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := u.Read(buf); err != nil {
		t.Fatalf("no echo: %v", err)
	}
	if obs.PassiveResponses() != 1 || len(evs.events()) != 1 {
		t.Error("a flow to another port was observed")
	}
}

// nameEnv is an observer with every source of names of TestNameFlow: the
// curated front cloudflare-ech.com, the configured front config.example,
// the public name learned.example learnt in the run, and the cache entry
// lateAddr -> late.example.
func nameEnv(t *testing.T) (*flow.Tracker, *dns.Observer, *dns.ECHNames) {
	t.Helper()
	tr := flow.NewTracker(&flowRecorder{}, flow.Options{UpdateInterval: time.Hour})
	t.Cleanup(func() { tr.Close(flow.ReasonStop) })
	ech := dns.NewECHNames(0, nil)
	ech.Add("learned.example", 300)
	cache := dns.NewCache(0, nil)
	cache.Add(lateAddr, "late.example", 300)
	obs := dns.NewObserver(dns.ObserverConfig{Cache: cache, ECHNames: ech, Fronts: dns.NewFronts([]string{"Config.Example"})})
	return tr, obs, ech
}

var (
	namedAddr = netip.MustParseAddr("203.0.113.10")
	lateAddr  = netip.MustParseAddr("203.0.113.11")
)

// TestNameFlow: priority sni > http > sni_outer > dns; with ECH the outer
// name is always sniOuter, an echFront if it is a known front (curated
// table, public names of the run, echFronts of the configuration), else
// the domain as sni_outer even over a DNS name; dnsName is always kept,
// and a cache name found at the ClientHello names only a flow without a
// name (ADR-075). A learnt front equal to the DNS name of the destination
// names the flow (finding 44); a curated one never does.
func TestNameFlow(t *testing.T) {
	tr, obs, _ := nameEnv(t)
	type want struct {
		domain, src, front, outer, dnsName string
		tls, ech                           bool
		alpn                               string
	}
	tls := func(host string, ech bool) sniff.Result {
		return sniff.Result{Proto: sniff.TLS, Host: host, ECH: ech, ALPN: "h2"}
	}
	for _, tc := range []struct {
		name string
		dns  string // name of the cache at open ("" none)
		dst  netip.Addr
		res  sniff.Result
		want want
	}{
		{"sni over dns", "dns.example", namedAddr, tls("sni.example", false),
			want{"sni.example", flow.DomainSNI, "", "", "dns.example", true, false, "h2"}},
		{"sni without dns", "", namedAddr, tls("sni.example", false),
			want{"sni.example", flow.DomainSNI, "", "", "", true, false, "h2"}},
		{"front name without ech is sni", "", namedAddr, tls("cloudflare-ech.com", false),
			want{"cloudflare-ech.com", flow.DomainSNI, "", "", "", true, false, "h2"}},
		{"ech outer name over dns", "dns.example", namedAddr, tls("public.example", true),
			want{"public.example", flow.DomainSNIOuter, "", "public.example", "dns.example", true, true, "h2"}},
		{"ech outer name without dns", "", namedAddr, tls("public.example", true),
			want{"public.example", flow.DomainSNIOuter, "", "public.example", "", true, true, "h2"}},
		{"curated front keeps dns", "dns.example", namedAddr, tls("cloudflare-ech.com", true),
			want{"dns.example", flow.DomainDNS, "cloudflare-ech.com", "cloudflare-ech.com", "dns.example", true, true, "h2"}},
		{"curated front without dns", "", namedAddr, tls("cloudflare-ech.com", true),
			want{"", "", "cloudflare-ech.com", "cloudflare-ech.com", "", true, true, "h2"}},
		{"run front keeps dns", "dns.example", namedAddr, tls("learned.example", true),
			want{"dns.example", flow.DomainDNS, "learned.example", "learned.example", "dns.example", true, true, "h2"}},
		{"configured front keeps dns", "dns.example", namedAddr, tls("config.example", true),
			want{"dns.example", flow.DomainDNS, "config.example", "config.example", "dns.example", true, true, "h2"}},
		{"learnt front that is the dns name", "learned.example", namedAddr, tls("learned.example", true),
			want{"learned.example", flow.DomainSNIOuter, "", "learned.example", "learned.example", true, true, "h2"}},
		{"curated front that is the dns name", "cloudflare-ech.com", namedAddr, tls("cloudflare-ech.com", true),
			want{"cloudflare-ech.com", flow.DomainDNS, "cloudflare-ech.com", "cloudflare-ech.com", "cloudflare-ech.com", true, true, "h2"}},
		{"tls without sni keeps dns", "dns.example", namedAddr, sniff.Result{Proto: sniff.TLS},
			want{"dns.example", flow.DomainDNS, "", "", "dns.example", true, false, ""}},
		{"http over dns", "dns.example", namedAddr, sniff.Result{Proto: sniff.HTTP, Host: "http.example"},
			want{"http.example", flow.DomainHTTP, "", "", "dns.example", false, false, ""}},
		{"http without host", "dns.example", namedAddr, sniff.Result{Proto: sniff.HTTP},
			want{"dns.example", flow.DomainDNS, "", "", "dns.example", false, false, ""}},
		{"late dns name under sni", "", lateAddr, tls("sni.example", false),
			want{"sni.example", flow.DomainSNI, "", "", "late.example", true, false, "h2"}},
		{"late dns name names a flow without a name", "", lateAddr, sniff.Result{Proto: sniff.TLS},
			want{"late.example", flow.DomainDNS, "", "", "late.example", true, false, ""}},
		{"late dns name under sni_outer", "", lateAddr, tls("public.example", true),
			want{"public.example", flow.DomainSNIOuter, "", "public.example", "late.example", true, true, "h2"}},
		{"late dns name under a front", "", lateAddr, tls("cloudflare-ech.com", true),
			want{"late.example", flow.DomainDNS, "cloudflare-ech.com", "cloudflare-ech.com", "late.example", true, true, "h2"}},
		{"unknown", "", namedAddr, sniff.Result{},
			want{"", "", "", "", "", false, false, ""}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			o := flow.Open{Proto: flow.ProtoTCP, Dst: netip.AddrPortFrom(tc.dst, 443)}
			if tc.dns != "" {
				o.Meta = flow.Meta{Domain: tc.dns, DomainSrc: flow.DomainDNS, DNSName: tc.dns}
			}
			r := tr.Open(o)
			nameFlow(r, tc.res, obs)
			m := r.Meta()
			got := want{m.Domain, m.DomainSrc, m.ECHFront, m.SNIOuter, m.DNSName, m.HasTLS, m.ECH, m.ALPN}
			if got != tc.want {
				t.Fatalf("meta %+v\nwant %+v", got, tc.want)
			}
		})
	}
	// Without an observer only the curated fronts are known.
	for host, wantFront := range map[string]bool{"cloudflare-ech.com": true, "learned.example": false, "config.example": false} {
		r := tr.Open(flow.Open{Proto: flow.ProtoTCP, Dst: netip.AddrPortFrom(namedAddr, 443)})
		nameFlow(r, tls(host, true), nil)
		if m := r.Meta(); (m.ECHFront == host) != wantFront || m.SNIOuter != host || (m.DomainSrc == flow.DomainSNIOuter) == wantFront {
			t.Errorf("without observer, %s: meta %+v", host, m)
		}
	}
}

// TestFrontsSurviveTheRunSet: filling the set of the run well beyond its
// 1024 names evicts only learnt names: the curated front and the
// configured ones stay fronts (requirement of ADR-075).
func TestFrontsSurviveTheRunSet(t *testing.T) {
	tr, obs, ech := nameEnv(t)
	for i := range 3 * dns.DefaultMaxECHNames {
		ech.Add(fmt.Sprintf("n%d.example", i), 300)
	}
	if obs.ECHNamesLen() != dns.DefaultMaxECHNames || obs.Front("learned.example") != dns.FrontNone {
		t.Fatalf("run set: len %d, learned.example %v", obs.ECHNamesLen(), obs.Front("learned.example"))
	}
	for _, host := range []string{"cloudflare-ech.com", "config.example"} {
		r := tr.Open(flow.Open{Proto: flow.ProtoTCP, Dst: netip.AddrPortFrom(namedAddr, 443)})
		nameFlow(r, sniff.Result{Proto: sniff.TLS, Host: host, ECH: true}, obs)
		if m := r.Meta(); m.ECHFront != host || m.DomainSrc != "" {
			t.Errorf("%s after the run set overflowed: %+v", host, m)
		}
	}
}

// TestNameFlowCNAMEChain: www.example.com is a CNAME of example.com, whose
// HTTPS record has the public name example.com (ADR-081). After the
// answers to A and HTTPS, a flow to the address with ECH and the outer
// name example.com keeps www.example.com as domain (from the DNS) and
// reports example.com as echFront: the owner of the record is a front for
// the name asked, not the destination.
func TestNameFlowCNAMEChain(t *testing.T) {
	tr := flow.NewTracker(&flowRecorder{}, flow.Options{UpdateInterval: time.Hour})
	t.Cleanup(func() { tr.Close(flow.ReasonStop) })
	obs := dns.NewObserver(dns.ObserverConfig{Cache: dns.NewCache(0, nil), ECHNames: dns.NewECHNames(0, nil), Fronts: dns.NewFronts(nil)})
	addr := netip.MustParseAddr("203.0.113.12")
	p := obs.Passive(1, 10123)
	for _, tc := range []struct {
		typ dnsmessage.Type
		rr  dnsmessage.Resource
	}{
		{dnsmessage.TypeA, dnsfake.A("example.com.", 60, addr)},
		{dnsmessage.TypeHTTPS, dnsfake.HTTPS("example.com.", 60, dnsfake.ECHConfigList(dnsfake.ECHConfig(dnsfake.ECHVersion, make([]byte, 32), "example.com")))},
	} {
		q := dnsfake.Query(1, "www.example.com.", tc.typ)
		p.Query(q)
		p.Response(dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.CNAME("www.example.com.", 300, "example.com."), tc.rr}, nil))
	}
	if obs.Lookup(addr) != "www.example.com" || obs.Front("example.com") != dns.FrontLearned {
		t.Fatalf("cache %q, front %v", obs.Lookup(addr), obs.Front("example.com"))
	}
	r := tr.Open(flow.Open{Proto: flow.ProtoTCP, Dst: netip.AddrPortFrom(addr, 443)})
	nameFlow(r, sniff.Result{Proto: sniff.TLS, Host: "example.com", ECH: true}, obs)
	if m := r.Meta(); m.Domain != "www.example.com" || m.DomainSrc != flow.DomainDNS || m.ECHFront != "example.com" ||
		m.SNIOuter != "example.com" || m.DNSName != "www.example.com" {
		t.Errorf("meta %+v", m)
	}
}
