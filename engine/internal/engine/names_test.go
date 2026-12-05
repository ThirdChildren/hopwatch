// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"testing"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

// TestDNSEventsAndFlowNames: an answer of the fake DNS reaches the sink as
// a dns event (uid of the query socket, upstream, origin resolver) and
// fills the IP->name cache (dnsCacheEntries); the next flow towards the
// address opens with the name asked as domain and dnsName.
func TestDNSEventsAndFlowNames(t *testing.T) {
	ts, _ := echoServers(t)
	srv, err := dnsfake.Start(func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{
			dnsfake.CNAME("www.example.org.", 300, "edge.cdn.example."),
			dnsfake.A("edge.cdn.example.", 60, remote),
		}, nil)
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(srv.Close)
	h := dnsHarness(t, srv, srv, "192.0.2.53")
	h.dnsQuery(t, 1)
	waitUntil(t, "dns event", func() bool { return len(ofType(h.sink.snapshot(), "dns")) == 1 })
	ev := ofType(h.sink.snapshot(), "dns")[0]
	answers, _ := ev["answers"].([]any)
	if ev["qname"] != "www.example.org" || ev["qtype"] != "A" || ev["rcode"] != 0.0 || ev["uid"] != float64(testUID) ||
		ev["via"] != "fake" || ev["upstream"] != "network" || ev["origin"] != "resolver" || ev["ttl"] != 60.0 ||
		len(answers) != 2 || answers[0] != "edge.cdn.example" || answers[1] != remote.String() {
		t.Errorf("dns event %v", ev)
	}
	if _, ok := ev["ms"].(float64); !ok {
		t.Errorf("dns event without ms: %v", ev)
	}
	for _, k := range []string{"ech", "err", "flowId"} {
		if _, ok := ev[k]; ok {
			t.Errorf("dns event with %s: %v", k, ev)
		}
	}
	if s := h.eng.Stats(); s.DNSCacheEntries != 1 || s.DNSMalformed != 0 || s.DNSOverload != 0 || s.DNSPassive != 0 {
		t.Errorf("stats %+v", s)
	}

	c, err := h.dial(ts.Port())
	if err != nil {
		t.Fatal(err)
	}
	roundTrip(t, c, "named")
	_ = c.Close()
	waitUntil(t, "flow_open", func() bool { return len(ofType(h.sink.snapshot(), "flow_open")) == 1 })
	o := ofType(h.sink.snapshot(), "flow_open")[0]
	if o["domain"] != "www.example.org" || o["domainSrc"] != "dns" || o["dnsName"] != "www.example.org" {
		t.Errorf("flow_open %v", o)
	}
}

// TestECHFrontsConfig: the curated table and echFronts are fronts with the
// fake DNS off, for the whole run; echFronts is not changed by
// UpdateConfig.
func TestECHFrontsConfig(t *testing.T) {
	cfg := batchConfig(50)
	cfg.ECHFronts = []string{"config.example"}
	h := newHarness(t, cfg, &fakeController{})
	if h.eng.names.Front("config.example") != dns.FrontLearned || h.eng.names.Front("cloudflare-ech.com") != dns.FrontCurated ||
		h.eng.names.Front("other.example") != dns.FrontNone {
		t.Error("fronts with the fake DNS off")
	}
	if err := h.eng.UpdateConfig(`{"echFronts": ["new.example"], "flowUpdateIntervalMs": 2000}`); err != nil {
		t.Fatal(err)
	}
	if h.eng.names.Front("config.example") != dns.FrontLearned || h.eng.names.Front("new.example") != dns.FrontNone {
		t.Error("UpdateConfig changed echFronts")
	}
	if s := h.eng.Stats(); s.ECHPublicNames != 0 || s.DNSCacheEntries != 0 {
		t.Errorf("stats %+v", s)
	}
}
