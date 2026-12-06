// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"errors"
	"net/netip"
	"strings"
	"testing"
)

const quad9 = `{"name": "dns.quad9.net", "addrs": ["9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"]}`

func TestParseConfigDoT(t *testing.T) {
	got, err := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dnsFallback": "network", "dotServer": ` + quad9 + `}`)
	if err != nil {
		t.Fatal(err)
	}
	if got.DNSUpstream != DNSUpstreamDoT || got.DNSFallback != DNSFallbackNetwork || got.DoTServer == nil ||
		got.DoTServer.Name != "dns.quad9.net" || len(got.DoTServer.Addrs) != 4 {
		t.Errorf("got %+v", got)
	}
	s := got.dotServer()
	if s.Name != "dns.quad9.net" || len(s.Addrs) != 4 || s.Addrs[0] != netip.MustParseAddr("9.9.9.9") {
		t.Errorf("dns server %+v", s)
	}
	// Defaults: network, none, no resolver.
	def, _ := ParseConfig(`{}`)
	if def.DNSUpstream != DNSUpstreamNetwork || def.DNSFallback != DNSFallbackNone || def.DoTServer != nil {
		t.Errorf("defaults %+v", def)
	}
	// The name is case-insensitive and stored in lower case; IPv4-mapped
	// addresses are used unmapped.
	got, err = ParseConfig(`{"dotServer": {"name": "One.One.One.One", "addrs": ["::ffff:1.1.1.1"]}}`)
	if err != nil || got.DoTServer.Name != "one.one.one.one" || got.dotServer().Addrs[0] != netip.MustParseAddr("1.1.1.1") {
		t.Errorf("got %+v, %v", got.DoTServer, err)
	}
	// A resolver without dot mode is accepted (and unused).
	if _, err := ParseConfig(`{"dnsUpstream": "network", "dotServer": ` + quad9 + `}`); err != nil {
		t.Errorf("network with a resolver: %v", err)
	}
	if _, err := ParseConfig(`{"dnsUpstream": "dot", "dotServer": null}`); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("dot with a null resolver: %v", err)
	}
}

// TestParseConfigDoTInvalid: every invalid value is rejected without
// echoing it.
func TestParseConfigDoTInvalid(t *testing.T) {
	long := strings.Repeat("a", 63) + "." + strings.Repeat("b", 63) + "." + strings.Repeat("c", 63) + "." + strings.Repeat("d", 62)
	if len(long) != 254 {
		t.Fatalf("long name of %d characters", len(long))
	}
	for _, bad := range []string{
		`"dnsUpstream": "dot"`, // no dotServer
		`"dnsUpstream": "DoT", "dotServer": ` + quad9,
		`"dnsUpstream": "tls", "dotServer": ` + quad9,
		`"dnsUpstream": ""`,
		`"dnsFallback": "clear"`,
		`"dnsFallback": ""`,
		`"dnsFallback": true`,
		`"dotServer": {"name": "", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "` + long + `", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "dns.quad9.net.", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "dns_quad9.net", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "-dns.quad9.net", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "dns..net", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "9.9.9.9", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "[2620:fe::fe]", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "dnś.example", "addrs": ["9.9.9.9"]}`,
		`"dotServer": {"name": "dns.quad9.net"}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": []}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["1.1.1.1", "1.1.1.2", "1.1.1.3", "1.1.1.4", "1.1.1.5"]}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["dns.quad9.net"]}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["9.9.9.9:853"]}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["0.0.0.0"]}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["::%wlan0"]}`, // found by FuzzParseConfig
		`"dnsServers": ["::%wlan0"]`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": ["224.0.0.1"]}`,
		`"dotServer": {"name": "dns.quad9.net", "addrs": [9]}`,
		`"dotServer": "dns.quad9.net"`,
		`"dotServer": ["9.9.9.9"]`,
	} {
		_, err := ParseConfig(`{` + bad + `}`)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("%s: err = %v, want ErrInvalidConfig", bad, err)
			continue
		}
		for _, v := range []string{"dns.quad9.net", "9.9.9.9", "clear", "tls", "dnś"} {
			if strings.Contains(bad, v) && strings.Contains(err.Error(), v) {
				t.Errorf("%s: the error echoes %q: %v", bad, v, err)
			}
		}
	}
	// 253 characters is the limit.
	if _, err := ParseConfig(`{"dotServer": {"name": "` + long[:253] + `", "addrs": ["9.9.9.9"]}}`); err != nil {
		t.Errorf("253 characters: %v", err)
	}
}

// TestDoTAddrsNotTheFakeDNS: the addresses of the DoT resolver follow the
// rules of dnsServers (ADR-071 point 7): never fakeDns, its /30, the IPv6
// /126 of the TUN (L9) or a loopback address, in Start and in
// UpdateConfig; loopback is refused even without fakeDns. No path can send
// a query back into the TUN.
func TestDoTAddrsNotTheFakeDNS(t *testing.T) {
	for _, bad := range []string{
		"10.111.222.2", "10.111.222.0", "10.111.222.1", "10.111.222.3", "::ffff:10.111.222.1", "::ffff:10.111.222.2",
		"fd00:6877::", "fd00:6877::1", "fd00:6877::3", "fd00:6877::2%wlan0",
		"127.0.0.1", "127.0.0.53", "::1", "::ffff:127.0.0.1",
	} {
		server := `{"name": "dns.quad9.net", "addrs": ["9.9.9.9", "` + bad + `"]}`
		_, err := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dotServer": ` + server + `}`)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("%s: err = %v, want ErrInvalidConfig", bad, err)
			continue
		}
		if strings.Contains(err.Error(), bad) {
			t.Errorf("%s: the error echoes the value: %v", bad, err)
		}
		base, perr := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dotServer": ` + quad9 + `}`)
		if perr != nil {
			t.Fatal(perr)
		}
		if next, uerr := base.ApplyUpdate(`{"dotServer": ` + server + `}`); !errors.Is(uerr, ErrInvalidConfig) || !next.Equal(base) {
			t.Errorf("%s: UpdateConfig = %v", bad, uerr)
		}
	}
	for _, bad := range []string{"127.0.0.1", "::1"} {
		if _, err := ParseConfig(`{"dotServer": {"name": "dns.test", "addrs": ["` + bad + `"]}}`); !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("loopback %s without fakeDns: %v", bad, err)
		}
	}
	for _, ok := range []string{"10.111.222.4", "192.168.1.1", "fe80::1%wlan0", "2620:fe::fe", "fd00:6877::4"} {
		if _, err := ParseConfig(`{"fakeDns": "10.111.222.2", "dotServer": {"name": "dns.test", "addrs": ["` + ok + `"]}}`); err != nil {
			t.Errorf("%s: %v", ok, err)
		}
	}
	// Validate checks the resolver against the fakeDns of the same Config.
	cfg, err := ParseConfig(`{"dotServer": {"name": "dns.test", "addrs": ["10.111.222.1"]}}`)
	if err != nil {
		t.Fatal(err)
	}
	cfg.FakeDNS = "10.111.222.2"
	if err := cfg.Validate(); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("Validate with fakeDns: %v", err)
	}
}

func TestApplyUpdateDoT(t *testing.T) {
	base, err := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1"]}`)
	if err != nil {
		t.Fatal(err)
	}
	// dot without a resolver: error, unchanged.
	if got, err := base.ApplyUpdate(`{"dnsUpstream": "dot"}`); !errors.Is(err, ErrInvalidConfig) || !got.Equal(base) {
		t.Errorf("dot without resolver: %+v, %v", got, err)
	}
	got, err := base.ApplyUpdate(`{"dnsUpstream": "dot", "dnsFallback": "network", "dotServer": ` + quad9 + `}`)
	if err != nil || got.DNSUpstream != DNSUpstreamDoT || got.DNSFallback != DNSFallbackNetwork || got.DoTServer == nil {
		t.Fatalf("got %+v, %v", got, err)
	}
	// Missing or null keys keep the resolver.
	for _, in := range []string{`{}`, `{"dotServer": null}`, `{"dnsUpstream": null, "dnsFallback": null}`} {
		next, err := got.ApplyUpdate(in)
		if err != nil || !next.Equal(got) {
			t.Errorf("%s: %+v, %v", in, next, err)
		}
	}
	// Back to the network DNS: the resolver is kept for later.
	next, err := got.ApplyUpdate(`{"dnsUpstream": "network"}`)
	if err != nil || next.DNSUpstream != DNSUpstreamNetwork || next.DoTServer == nil {
		t.Errorf("network: %+v, %v", next, err)
	}
	// The result does not alias the input.
	next.DoTServer.Addrs[0] = "192.0.2.99"
	if got.DoTServer.Addrs[0] != "9.9.9.9" {
		t.Error("ApplyUpdate aliases dotServer")
	}
	// Config() returns a deep copy too.
	c := got.clone()
	c.DoTServer.Name = "x.example"
	if got.DoTServer.Name != "dns.quad9.net" {
		t.Error("clone aliases dotServer")
	}
}
