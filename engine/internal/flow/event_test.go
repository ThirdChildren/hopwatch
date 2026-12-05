// SPDX-License-Identifier: GPL-3.0-or-later

package flow

import (
	"encoding/json"
	"net/netip"
	"testing"
	"unicode/utf8"
)

func decode(t *testing.T, b []byte) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("invalid JSON %s: %v", b, err)
	}
	return m
}

func TestEventJSON(t *testing.T) {
	tests := []struct {
		name string
		ev   Event
		want string
	}{
		{"open v4 without name", Event{Kind: KindOpen, ID: 1843, Ts: 1764150031000, Proto: 6,
			Src: netip.MustParseAddrPort("10.111.222.1:48211"), Dst: netip.MustParseAddrPort("203.0.113.53:443"), UID: 10234},
			`{"t":"flow_open","id":1843,"ts":1764150031000,"proto":6,"src":"10.111.222.1:48211","dst":"203.0.113.53:443","uid":10234,"domainSrc":"none"}`},
		{"open v6 with name and geo", Event{Kind: KindOpen, ID: 1842, Ts: 1764150000123, Proto: 17,
			Src: netip.MustParseAddrPort("[fd00:6877::1]:40122"), Dst: netip.MustParseAddrPort("[2001:db8::1]:443"), UID: -1,
			Meta: Meta{Domain: "example.org", DomainSrc: DomainDNS, Geo: &Geo{CC: "US", ASN: 64500, Org: "Example Org", Acc: "country"}}},
			`{"t":"flow_open","id":1842,"ts":1764150000123,"proto":17,"src":"[fd00:6877::1]:40122","dst":"[2001:db8::1]:443","uid":-1,"domain":"example.org","domainSrc":"dns","geo":{"cc":"US","asn":64500,"org":"Example Org","acc":"country"}}`},
		{"update with metadata", Event{Kind: KindUpdate, ID: 1842, Ts: 1764150001200, Up: 517,
			Meta: Meta{Domain: "www.example.org", DomainSrc: DomainSNI, ALPN: "h2", HasTLS: true}},
			`{"t":"flow_update","id":1842,"ts":1764150001200,"up":517,"down":0,"domain":"www.example.org","domainSrc":"sni","alpn":"h2","ech":false}`},
		{"update bytes only", Event{Kind: KindUpdate, ID: 1842, Ts: 1764150006200, Up: 5120, Down: 20480},
			`{"t":"flow_update","id":1842,"ts":1764150006200,"up":5120,"down":20480}`},
		{"update ech without alpn", Event{Kind: KindUpdate, ID: 7, Ts: 1, Meta: Meta{ECH: true, HasTLS: true}},
			`{"t":"flow_update","id":7,"ts":1,"up":0,"down":0,"ech":true}`},
		{"update sni_outer", Event{Kind: KindUpdate, ID: 9, Ts: 2, Up: 600,
			Meta: Meta{Domain: "grease.example", DomainSrc: DomainSNIOuter, ALPN: "h2", ECH: true, HasTLS: true}},
			`{"t":"flow_update","id":9,"ts":2,"up":600,"down":0,"domain":"grease.example","domainSrc":"sni_outer","alpn":"h2","ech":true}`},
		{"update ech front", Event{Kind: KindUpdate, ID: 10, Ts: 3, Up: 600,
			Meta: Meta{ECH: true, HasTLS: true, ECHFront: "cover.example"}},
			`{"t":"flow_update","id":10,"ts":3,"up":600,"down":0,"ech":true,"echFront":"cover.example"}`},
		{"open with dns name", Event{Kind: KindOpen, ID: 11, Ts: 4, Proto: 6,
			Src: netip.MustParseAddrPort("10.111.222.1:48211"), Dst: netip.MustParseAddrPort("203.0.113.53:443"), UID: 10234,
			Meta: Meta{Domain: "example.org", DomainSrc: DomainDNS, DNSName: "example.org"}},
			`{"t":"flow_open","id":11,"ts":4,"proto":6,"src":"10.111.222.1:48211","dst":"203.0.113.53:443","uid":10234,"domain":"example.org","domainSrc":"dns","dnsName":"example.org"}`},
		{"update sni_outer over dns (ADR-075)", Event{Kind: KindUpdate, ID: 12, Ts: 5, Up: 600,
			Meta: Meta{Domain: "news.example.net", DomainSrc: DomainSNIOuter, SNIOuter: "news.example.net", ALPN: "h2", ECH: true, HasTLS: true}},
			`{"t":"flow_update","id":12,"ts":5,"up":600,"down":0,"domain":"news.example.net","domainSrc":"sni_outer","alpn":"h2","ech":true,"sniOuter":"news.example.net"}`},
		{"update front with late dns name", Event{Kind: KindUpdate, ID: 13, Ts: 6, Up: 600,
			Meta: Meta{ECH: true, HasTLS: true, ECHFront: "cloudflare-ech.com", SNIOuter: "cloudflare-ech.com", DNSName: "www.example.org"}},
			`{"t":"flow_update","id":13,"ts":6,"up":600,"down":0,"ech":true,"echFront":"cloudflare-ech.com","sniOuter":"cloudflare-ech.com","dnsName":"www.example.org"}`},
		{"close fin", Event{Kind: KindClose, ID: 1842, Ts: 1764150030000, Up: 6144, Down: 40960, Reason: ReasonFIN},
			`{"t":"flow_close","id":1842,"ts":1764150030000,"up":6144,"down":40960,"reason":"fin"}`},
		{"close dial failed", Event{Kind: KindClose, ID: 1843, Ts: 1764150031001, Reason: ReasonDialFailed, Err: "unreachable"},
			`{"t":"flow_close","id":1843,"ts":1764150031001,"up":0,"down":0,"reason":"dial_failed","err":"unreachable"}`},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got := string(tt.ev.AppendJSON(nil))
			if got != tt.want {
				t.Errorf("got  %s\nwant %s", got, tt.want)
			}
			decode(t, []byte(got))
		})
	}
}

func TestMerge(t *testing.T) {
	a := Event{Kind: KindUpdate, ID: 1, Ts: 10, Up: 5, Meta: Meta{Domain: "a.example", DomainSrc: DomainSNI, ALPN: "h2", HasTLS: true}}
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 20, Up: 8, Down: 3})
	if a.Ts != 20 || a.Up != 8 || a.Down != 3 || a.Meta.Domain != "a.example" || a.Meta.ALPN != "h2" {
		t.Errorf("merge kept %+v", a)
	}
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 30, Up: 9, Down: 3, Meta: Meta{ECH: true, HasTLS: true}})
	if !a.Meta.ECH || a.Meta.ALPN != "" || a.Meta.Domain != "a.example" {
		t.Errorf("newer TLS metadata did not win: %+v", a.Meta)
	}
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 40, Up: 9, Down: 3, Meta: Meta{ECHFront: "cover.example"}})
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 50, Up: 9, Down: 4})
	if a.Meta.ECHFront != "cover.example" || !a.Meta.ECH || a.Down != 4 {
		t.Errorf("echFront lost in a merge: %+v", a)
	}
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 60, Up: 9, Down: 4, Meta: Meta{SNIOuter: "cover.example"}})
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 70, Up: 9, Down: 4, Meta: Meta{DNSName: "dns.example"}})
	a.Merge(&Event{Kind: KindUpdate, ID: 1, Ts: 80, Up: 9, Down: 5})
	if a.Meta.SNIOuter != "cover.example" || a.Meta.DNSName != "dns.example" || a.Meta.ECHFront != "cover.example" {
		t.Errorf("sniOuter or dnsName lost in a merge: %+v", a.Meta)
	}
}

func TestAppendJSONStringMatchesEncodingJSON(t *testing.T) {
	for _, s := range []string{"", "plain", `q"uote`, `back\slash`, "nl\nnr\rtab\t", "\x00\x01\x1f\x7f",
		"<a&b>", "é ü 漢字 😀", "  ", "bad\xffutf8\xc3"} {
		got := AppendJSONString(nil, s)
		var back string
		if err := json.Unmarshal(got, &back); err != nil {
			t.Fatalf("AppendJSONString(%q) = %s: %v", s, got, err)
		}
		want := s
		if !utf8.ValidString(s) {
			want = string([]rune(s)) // invalid bytes become U+FFFD
		}
		if back != want {
			t.Errorf("round trip of %q = %q", s, back)
		}
	}
}

func FuzzAppendJSONString(f *testing.F) {
	for _, s := range []string{"", "example.org", "\x00\"\\ ", "\xff\xfe"} {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, s string) {
		got := AppendJSONString(nil, s)
		var back string
		if err := json.Unmarshal(got, &back); err != nil {
			t.Fatalf("AppendJSONString(%q) = %s: %v", s, got, err)
		}
		if utf8.ValidString(s) && back != s {
			t.Fatalf("round trip of %q = %q", s, back)
		}
	})
}

func BenchmarkEventAppendJSON(b *testing.B) {
	ev := Event{Kind: KindOpen, ID: 1842, Ts: 1764150000123, Proto: 6,
		Src: netip.MustParseAddrPort("10.111.222.1:48211"), Dst: netip.MustParseAddrPort("203.0.113.53:443"), UID: 10234,
		Meta: Meta{Domain: "example.org", DomainSrc: DomainDNS}}
	buf := make([]byte, 0, 512)
	b.ReportAllocs()
	for b.Loop() {
		buf = ev.AppendJSON(buf[:0])
	}
}
