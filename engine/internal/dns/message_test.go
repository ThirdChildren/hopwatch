// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"fmt"
	"net/netip"
	"slices"
	"testing"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

func TestIsQueryAndResponse(t *testing.T) {
	q := dnsfake.Query(0x1234, "example.org.", dnsmessage.TypeA)
	if !isQuery(q) || isQuery(q[:11]) {
		t.Error("isQuery")
	}
	r := dnsfake.Reply(q, nil, nil)
	if isQuery(r) || !isResponseTo(r, 0x1234) || isResponseTo(r, 0x1235) || isResponseTo(q, 0x1234) {
		t.Error("isResponseTo")
	}
}

func TestServFail(t *testing.T) {
	q := dnsfake.Query(0xbeef, "example.org.", dnsmessage.TypeAAAA)
	var p dnsmessage.Parser
	h, err := p.Start(servFail(q))
	if err != nil {
		t.Fatal(err)
	}
	if h.ID != 0xbeef || !h.Response || h.RCode != dnsmessage.RCodeServerFailure || !h.RecursionDesired || !h.RecursionAvailable {
		t.Errorf("header %+v", h)
	}
	qs, err := p.AllQuestions()
	if err != nil || len(qs) != 1 || qs[0].Name.String() != "example.org." || qs[0].Type != dnsmessage.TypeAAAA {
		t.Errorf("questions %v, %v", qs, err)
	}
	// A query that does not parse beyond the header: header only.
	junk := append(slices.Clone(q[:12]), 0xff, 0xff)
	junk[2] |= 0x01 // RD
	r := servFail(junk)
	if len(r) != 12 || !isResponseTo(r, 0xbeef) || r[3]&0x0f != 2 || r[2]&0x01 == 0 {
		t.Errorf("header-only SERVFAIL % x", r)
	}
}

func scan(resp []byte) []string {
	var out []string
	scanECHNames(resp, func(n string, ttl uint32) { out = append(out, fmt.Sprintf("%s/%d", n, ttl)) })
	return out
}

func TestScanECHNames(t *testing.T) {
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeHTTPS)
	list := dnsfake.ECHConfigList(cfg("cover.example"))
	a := dnsfake.A("www.example.org.", 30, netip.MustParseAddr("192.0.2.1"))
	for _, tc := range []struct {
		name        string
		answers     []dnsmessage.Resource
		additionals []dnsmessage.Resource
		want        []string
	}{
		{"https answer", []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, list)}, nil, []string{"cover.example/300"}},
		{"svcb additional", []dnsmessage.Resource{a}, []dnsmessage.Resource{dnsfake.SVCB("_dns.example.org.", 60, dnsfake.ECHConfigList(cfg("svcb.example")))}, []string{"svcb.example/60"}},
		{"no ech param", []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, nil), a}, nil, nil},
		{"several records", []dnsmessage.Resource{
			dnsfake.HTTPS("www.example.org.", 10, list),
			dnsfake.HTTPS("www.example.org.", 20, dnsfake.ECHConfigList(cfg("b.example"), cfg("c.example"))),
		}, nil, []string{"cover.example/10", "b.example/20", "c.example/20"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := scan(dnsfake.Reply(q, tc.answers, tc.additionals)); !slices.Equal(got, tc.want) {
				t.Errorf("got %q, want %q", got, tc.want)
			}
		})
	}

	// A malformed HTTPS record (parameters out of order) is skipped; the
	// next record is still read.
	bad := dnsfake.HTTPS("www.example.org.", 1, list)
	good := dnsfake.HTTPS("www.example.org.", 2, dnsfake.ECHConfigList(cfg("after.example")))
	resp := dnsfake.Reply(q, []dnsmessage.Resource{bad, good}, nil)
	// The ALPN key (1) of the first record becomes 7, after the ech key
	// (5): out of order.
	i := indexOf(resp, []byte{0, 1, 0, 3, 2, 'h', '2'})
	if i < 0 {
		t.Fatal("alpn parameter not found")
	}
	resp[i+1] = 7
	if got := scan(resp); !slices.Equal(got, []string{"after.example/2"}) {
		t.Errorf("after a malformed record: %q", got)
	}

	// Truncated messages and junk never panic.
	full := dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, list)}, nil)
	for n := range len(full) {
		scan(full[:n])
	}

	// At most maxNamesPerMessage names per message.
	var many []dnsmessage.Resource
	for i := range 10 {
		many = append(many, dnsfake.HTTPS("www.example.org.", 1, dnsfake.ECHConfigList(cfg(fmt.Sprintf("a%d.example", i)), cfg(fmt.Sprintf("b%d.example", i)))))
	}
	if got := scan(dnsfake.Reply(q, many, nil)); len(got) != maxNamesPerMessage {
		t.Errorf("%d names from one message, want %d", len(got), maxNamesPerMessage)
	}
}

func indexOf(b, sub []byte) int {
	for i := 0; i+len(sub) <= len(b); i++ {
		if slices.Equal(b[i:i+len(sub)], sub) {
			return i
		}
	}
	return -1
}

func BenchmarkScanECHNames(b *testing.B) {
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeHTTPS)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.HTTPS("www.example.org.", 300, dnsfake.ECHConfigList(cfg("cover.example")))}, nil)
	b.ReportAllocs()
	for b.Loop() {
		scanECHNames(resp, func(string, uint32) {})
	}
}

func BenchmarkScanECHNamesA(b *testing.B) {
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)
	resp := dnsfake.Reply(q, []dnsmessage.Resource{
		dnsfake.A("www.example.org.", 30, netip.MustParseAddr("192.0.2.1")),
		dnsfake.A("www.example.org.", 30, netip.MustParseAddr("192.0.2.2")),
	}, nil)
	b.ReportAllocs()
	for b.Loop() {
		scanECHNames(resp, func(string, uint32) {})
	}
}
