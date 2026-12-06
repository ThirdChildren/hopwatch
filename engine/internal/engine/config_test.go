// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"errors"
	"log/slog"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"testing"

	"go.uber.org/goleak"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

func TestParseConfigDefaults(t *testing.T) {
	for _, in := range []string{"", "   \n\t", "{}", "null", " { } "} {
		got, err := ParseConfig(in)
		if err != nil {
			t.Fatalf("ParseConfig(%q): unexpected error: %v", in, err)
		}
		if !got.Equal(DefaultConfig()) {
			t.Errorf("ParseConfig(%q) = %+v, want defaults %+v", in, got, DefaultConfig())
		}
	}
}

func TestDefaultConfigIsValid(t *testing.T) {
	if err := DefaultConfig().Validate(); err != nil {
		t.Fatalf("DefaultConfig().Validate() = %v", err)
	}
}

func TestParseConfigValues(t *testing.T) {
	got, err := ParseConfig(`{"mtu": 1400, "logLevel": " DEBUG ", "batchIntervalMs": 250}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := DefaultConfig()
	want.MTU, want.LogLevel, want.BatchIntervalMs = 1400, "debug", 250
	if !got.Equal(want) {
		t.Errorf("got %+v, want %+v", got, want)
	}
	if got.SlogLevel() != slog.LevelDebug {
		t.Errorf("SlogLevel() = %v, want debug", got.SlogLevel())
	}
}

func TestParseConfigPartialKeepsDefaults(t *testing.T) {
	got, err := ParseConfig(`{"mtu": 1280}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := DefaultConfig()
	want.MTU = 1280
	if !got.Equal(want) {
		t.Errorf("got %+v, want %+v", got, want)
	}
}

func TestParseConfigNullValueKeepsDefault(t *testing.T) {
	got, err := ParseConfig(`{"mtu": null, "logLevel": null}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !got.Equal(DefaultConfig()) {
		t.Errorf("got %+v, want defaults", got)
	}
}

func TestParseConfigIgnoresUnknownKeys(t *testing.T) {
	// The full example from docs/ENGINE_API.md, with keys that belong to
	// later milestones (probes), must be accepted.
	in := `{ "mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500,
	  "fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1", "fe80::1%wlan0"],
	  "dnsUpstream": "dot", "dnsFallback": "none",
	  "dotServer": {"name": "dns.quad9.net", "addrs": ["9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"]},
	  "flowUpdateIntervalMs": 5000,
	  "probes": { "passiveRtt": true, "activeRtt": false, "traceroute": "off", "allowDirectWithUpstream": false },
	  "someFutureKey": [1, 2, {"x": null}]
	}`
	got, err := ParseConfig(in)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := DefaultConfig()
	want.FakeDNS = "10.111.222.2"
	want.DNSServers = []string{"192.0.2.1", "fe80::1%wlan0"}
	want.DNSUpstream = DNSUpstreamDoT
	want.DoTServer = &DoTServerConfig{Name: "dns.quad9.net", Addrs: []string{"9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"}}
	if !got.Equal(want) {
		t.Errorf("got %+v, want %+v", got, want)
	}
}

func TestParseConfigFlowUpdateIntervalRange(t *testing.T) {
	for _, tt := range []struct {
		ms      string
		wantErr bool
	}{
		{"999", true}, {"1000", false}, {"5000", false}, {"60000", false}, {"60001", true}, {"0", true},
	} {
		got, err := ParseConfig(`{"flowUpdateIntervalMs": ` + tt.ms + `}`)
		if (err != nil) != tt.wantErr {
			t.Errorf("flowUpdateIntervalMs %s: err = %v, wantErr %v", tt.ms, err, tt.wantErr)
		}
		if err == nil && strconv.Itoa(got.FlowUpdateIntervalMs) != tt.ms {
			t.Errorf("flowUpdateIntervalMs %s: got %d", tt.ms, got.FlowUpdateIntervalMs)
		}
	}
}

func TestParseConfigFakeDNS(t *testing.T) {
	for _, ok := range []string{"10.111.222.2", "192.0.2.53", "100.64.0.1"} {
		if _, err := ParseConfig(`{"fakeDns": "` + ok + `"}`); err != nil {
			t.Errorf("fakeDns %q: unexpected error %v", ok, err)
		}
	}
	for _, bad := range []string{"fd00::2", "::ffff:10.0.0.2", "0.0.0.0", "127.0.0.1", "224.0.0.1",
		"255.255.255.255", "169.254.1.1", "dns.example", "10.111.222.2:53", " 10.111.222.2", "010.1.1.1"} {
		_, err := ParseConfig(`{"fakeDns": "` + bad + `"}`)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("fakeDns %q: err = %v, want ErrInvalidConfig", bad, err)
		} else if strings.Contains(err.Error(), bad) {
			t.Errorf("fakeDns %q: error echoes the value: %v", bad, err)
		}
	}
	if _, err := ParseConfig(`{"fakeDns": 3}`); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("fakeDns 3: err = %v, want ErrInvalidConfig", err)
	}
}

func TestParseConfigDNSServers(t *testing.T) {
	got, err := ParseConfig(`{"dnsServers": ["192.0.2.1", "2001:db8::53", "fe80::1%wlan0", "fe80::2%3", "10.0.0.1"]}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(got.DNSServers) != 5 {
		t.Errorf("DNSServers = %v", got.DNSServers)
	}
	eight := `["1.1.1.1","1.1.1.2","1.1.1.3","1.1.1.4","1.1.1.5","1.1.1.6","1.1.1.7","1.1.1.8"]`
	if _, err := ParseConfig(`{"dnsServers": ` + eight + `}`); err != nil {
		t.Errorf("8 servers: unexpected error %v", err)
	}
	for _, bad := range []string{
		`["1.1.1.1","1.1.1.2","1.1.1.3","1.1.1.4","1.1.1.5","1.1.1.6","1.1.1.7","1.1.1.8","1.1.1.9"]`,
		`["dns.example"]`, `["192.0.2.1:53"]`, `["0.0.0.0"]`, `["::"]`, `["ff02::fb"]`, `["224.0.0.251"]`,
		`["255.255.255.255"]`, `["fe80::1%"]`, `["fe80::1%` + strings.Repeat("x", 65) + `"]`, `[""]`,
		`["192.0.2.1", 5]`, `"192.0.2.1"`, `{"a": 1}`,
	} {
		_, err := ParseConfig(`{"dnsServers": ` + bad + `}`)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("dnsServers %s: err = %v, want ErrInvalidConfig", bad, err)
		}
	}
	for _, empty := range []string{`[]`, `null`} {
		got, err := ParseConfig(`{"dnsServers": ` + empty + `}`)
		if err != nil || len(got.DNSServers) != 0 {
			t.Errorf("dnsServers %s = (%v, %v), want empty", empty, got.DNSServers, err)
		}
	}
}

// TestDNSServersNotTheRelay: with fakeDns set, dnsServers may not point at
// the fake DNS, its TUN /30, the IPv6 /126 of the TUN (fd00:6877::/126,
// privacy review of P7b, L9; with or without a zone) or a loopback address
// (the relay would loop or reach a resolver outside the VPN); errors do
// not echo the value. Without fakeDns they are not used and only the
// general rules apply.
func TestDNSServersNotTheRelay(t *testing.T) {
	for _, bad := range []string{
		"10.111.222.2", "10.111.222.0", "10.111.222.1", "10.111.222.3", "::ffff:10.111.222.1",
		"fd00:6877::", "fd00:6877::1", "fd00:6877::2", "fd00:6877::3", "fd00:6877::1%wlan0", "FD00:6877:0:0::3",
		"127.0.0.1", "127.0.0.53", "::1", "::ffff:127.0.0.1",
	} {
		in := `{"fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1", "` + bad + `"]}`
		_, err := ParseConfig(in)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("%s: err = %v, want ErrInvalidConfig", bad, err)
			continue
		}
		if strings.Contains(err.Error(), bad) {
			t.Errorf("%s: the error echoes the value: %v", bad, err)
		}
		// UpdateConfig goes through the same validation.
		base, perr := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1"]}`)
		if perr != nil {
			t.Fatal(perr)
		}
		if next, uerr := base.ApplyUpdate(`{"dnsServers": ["` + bad + `"]}`); !errors.Is(uerr, ErrInvalidConfig) || !next.Equal(base) {
			t.Errorf("%s: UpdateConfig = %v", bad, uerr)
		}
	}
	for _, ok := range []string{"10.111.222.4", "10.111.221.255", "192.168.1.1", "fe80::1%wlan0",
		"fd00:6877::4", "fd00:6876:ffff:ffff:ffff:ffff:ffff:ffff", "fd00::53"} {
		if _, err := ParseConfig(`{"fakeDns": "10.111.222.2", "dnsServers": ["` + ok + `"]}`); err != nil {
			t.Errorf("%s: %v", ok, err)
		}
	}
	if _, err := ParseConfig(`{"dnsServers": ["127.0.0.1"]}`); err != nil {
		t.Errorf("loopback without fakeDns: %v", err)
	}
}

func TestApplyUpdate(t *testing.T) {
	base := DefaultConfig()
	base.FakeDNS = "10.111.222.2"
	base.DNSServers = []string{"192.0.2.1"}

	// Only the accepted keys change; the others are ignored.
	got, err := base.ApplyUpdate(`{"dnsServers": ["2001:db8::53"], "flowUpdateIntervalMs": 2000,
	  "mtu": 9000, "logLevel": "debug", "fakeDns": "", "batchIntervalMs": 50, "echFronts": ["a.example"]}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := base
	want.DNSServers = []string{"2001:db8::53"}
	want.FlowUpdateIntervalMs = 2000
	if !got.Equal(want) {
		t.Errorf("got %+v, want %+v", got, want)
	}
	// A missing or null key keeps the current value.
	for _, in := range []string{``, `{}`, `null`, `{"dnsServers": null}`, `{"flowUpdateIntervalMs": null}`} {
		got, err := base.ApplyUpdate(in)
		if err != nil || !got.Equal(base) {
			t.Errorf("ApplyUpdate(%q) = (%+v, %v), want the base config", in, got, err)
		}
	}
	// An empty list clears the servers.
	if got, err := base.ApplyUpdate(`{"dnsServers": []}`); err != nil || len(got.DNSServers) != 0 {
		t.Errorf("empty dnsServers = (%v, %v)", got.DNSServers, err)
	}
	// Invalid values: error, config unchanged.
	for _, in := range []string{`{"flowUpdateIntervalMs": 10}`, `{"dnsServers": ["x"]}`,
		`{"dnsServers": ["192.0.2.9"], "flowUpdateIntervalMs": 0}`, `{`, `[]`,
		`{"pad": "` + strings.Repeat("x", maxConfigBytes) + `"}`} {
		got, err := base.ApplyUpdate(in)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("ApplyUpdate(%.40q): err = %v, want ErrInvalidConfig", in, err)
		}
		if !got.Equal(base) {
			t.Errorf("ApplyUpdate(%.40q) changed the config: %+v", in, got)
		}
	}
	// The result does not alias the input.
	upd, _ := base.ApplyUpdate(`{"dnsServers": ["192.0.2.7"]}`)
	upd.DNSServers[0] = "192.0.2.8"
	if base.DNSServers[0] != "192.0.2.1" {
		t.Error("ApplyUpdate aliases the slices")
	}
}

func TestParseConfigMTURange(t *testing.T) {
	tests := []struct {
		mtu     string
		wantErr bool
	}{
		{"1279", true},
		{"1280", false},
		{"1500", false},
		{"9000", false},
		{"9001", true},
		{"0", true},
		{"-1500", true},
	}
	for _, tt := range tests {
		_, err := ParseConfig(`{"mtu": ` + tt.mtu + `}`)
		if (err != nil) != tt.wantErr {
			t.Errorf("mtu %s: err = %v, wantErr %v", tt.mtu, err, tt.wantErr)
		}
		if err != nil && !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("mtu %s: error %v does not wrap ErrInvalidConfig", tt.mtu, err)
		}
	}
}

func TestParseConfigBatchIntervalRange(t *testing.T) {
	tests := []struct {
		ms      string
		wantErr bool
	}{
		{"49", true},
		{"50", false},
		{"10000", false},
		{"10001", true},
	}
	for _, tt := range tests {
		_, err := ParseConfig(`{"batchIntervalMs": ` + tt.ms + `}`)
		if (err != nil) != tt.wantErr {
			t.Errorf("batchIntervalMs %s: err = %v, wantErr %v", tt.ms, err, tt.wantErr)
		}
	}
}

func TestParseConfigLogLevels(t *testing.T) {
	for _, lvl := range []string{"debug", "info", "warn", "error", "Warn"} {
		if _, err := ParseConfig(`{"logLevel": "` + lvl + `"}`); err != nil {
			t.Errorf("logLevel %q: unexpected error %v", lvl, err)
		}
	}
	for _, lvl := range []string{"", "verbose", "trace", "warning"} {
		if _, err := ParseConfig(`{"logLevel": "` + lvl + `"}`); !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("logLevel %q: err = %v, want ErrInvalidConfig", lvl, err)
		}
	}
}

func TestParseConfigMalformed(t *testing.T) {
	inputs := []string{
		`{`,
		`{"mtu": 1500,}`,
		`[]`,
		`"mtu"`,
		`42`,
		`{"mtu": "1500"}`,
		`{"mtu": 1500.5}`,
		`{"logLevel": 3}`,
		`{"mtu": 1500} trailing`,
	}
	for _, in := range inputs {
		_, err := ParseConfig(in)
		if !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("ParseConfig(%q): err = %v, want ErrInvalidConfig", in, err)
		}
	}
}

func TestParseConfigErrorDoesNotEchoInput(t *testing.T) {
	const secret = "doh:https://private.example/secret-token"
	_, err := ParseConfig(`{"logLevel": "` + secret + `"}`)
	if err == nil {
		t.Fatal("expected an error")
	}
	if strings.Contains(err.Error(), secret) {
		t.Errorf("error message leaks input: %v", err)
	}
}

func TestParseConfigTooLarge(t *testing.T) {
	in := `{"pad": "` + strings.Repeat("x", maxConfigBytes) + `"}`
	if _, err := ParseConfig(in); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("err = %v, want ErrInvalidConfig", err)
	}
}

func FuzzParseConfig(f *testing.F) {
	f.Add(`{"mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500}`)
	f.Add(`{"fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1", "fe80::1%wlan0"], "flowUpdateIntervalMs": 5000}`)
	f.Add(`{}`)
	f.Add(`{"fakeDns": "10.111.222.2", "dnsServers": ["10.111.222.3", "::1"]}`)
	f.Add(`[`)
	// DoT (M1-P5c).
	f.Add(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dnsFallback": "none", "dotServer": ` + quad9 + `}`)
	f.Add(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dnsFallback": "network", "dotServer": {"name": "One.One.One.One", "addrs": ["::ffff:1.1.1.1", "fe80::1%wlan0"]}}`)
	f.Add(`{"fakeDns": "10.111.222.2", "dnsUpstream": "dot", "dotServer": {"name": "dns.test", "addrs": ["10.111.222.1", "::ffff:127.0.0.1"]}}`)
	f.Add(`{"dnsUpstream": "dot", "dotServer": null}`)
	f.Add(`{"dotServer": {"name": "9.9.9.9", "addrs": []}}`)
	// echFronts (M1-P5b).
	f.Add(`{"echFronts": ["Cover.Example", "not a name", "cover.example", "b.example."]}`)
	f.Add(`{"echFronts": "a.example"}`)
	f.Fuzz(func(t *testing.T, in string) {
		cfg, err := ParseConfig(in)
		if err != nil {
			if !errors.Is(err, ErrInvalidConfig) {
				t.Fatalf("error does not wrap ErrInvalidConfig: %v", err)
			}
			return
		}
		if verr := cfg.Validate(); verr != nil {
			t.Fatalf("ParseConfig returned an invalid config: %v", verr)
		}
		checkRelayable(t, cfg)
		// UpdateConfig with the same input never yields an invalid config.
		next, uerr := cfg.ApplyUpdate(in)
		if uerr != nil && !errors.Is(uerr, ErrInvalidConfig) {
			t.Fatalf("ApplyUpdate error does not wrap ErrInvalidConfig: %v", uerr)
		}
		if verr := next.Validate(); verr != nil {
			t.Fatalf("ApplyUpdate returned an invalid config: %v", verr)
		}
		checkRelayable(t, next)
		if len(cfg.ECHFronts) > MaxECHFronts || !slices.Equal(dns.NormalizeFronts(cfg.ECHFronts), cfg.ECHFronts) ||
			!slices.Equal(next.ECHFronts, cfg.ECHFronts) {
			t.Fatalf("echFronts %q not normalised or changed by an update (%q)", cfg.ECHFronts, next.ECHFronts)
		}
	})
}

// TestParseConfigECHFronts: up to 1024 names (ADR-075), kept in lower
// case without the trailing dot, invalid ones dropped without error,
// duplicates once; 1025 entries
// are an error, even if some are invalid; the error does not echo them.
func TestParseConfigECHFronts(t *testing.T) {
	got, err := ParseConfig(`{"echFronts": ["Cover.Example", "cover.example", "not a name", "", "1.2.3.4",
	  "xn--bcher-kva.example", "trailing.example.", "` + strings.Repeat("a", 64) + `.example", "b.example"]}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if want := []string{"cover.example", "xn--bcher-kva.example", "trailing.example", "b.example"}; !slices.Equal(got.ECHFronts, want) {
		t.Errorf("echFronts = %q, want %q", got.ECHFronts, want)
	}
	names := make([]string, MaxECHFronts+1)
	for i := range names {
		names[i] = strconv.Quote("front-" + strconv.Itoa(i) + ".example")
	}
	in := func(n int) string { return `{"echFronts": [` + strings.Join(names[:n], ",") + `]}` }
	if got, err := ParseConfig(in(MaxECHFronts)); err != nil || len(got.ECHFronts) != MaxECHFronts {
		t.Errorf("1024 names: %d kept, err %v", len(got.ECHFronts), err)
	}
	_, err = ParseConfig(in(MaxECHFronts + 1))
	if !errors.Is(err, ErrInvalidConfig) || strings.Contains(err.Error(), "front-") {
		t.Errorf("1025 names: err = %v, want ErrInvalidConfig without the names", err)
	}
	names[0] = `"not a name"`
	if _, err := ParseConfig(in(MaxECHFronts + 1)); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("1025 entries, one invalid: err = %v, want ErrInvalidConfig", err)
	}
	for _, bad := range []string{`"a.example"`, `[1]`, `{"a": 1}`} {
		if _, err := ParseConfig(`{"echFronts": ` + bad + `}`); !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("echFronts %s: err = %v, want ErrInvalidConfig", bad, err)
		}
	}
	for _, empty := range []string{`[]`, `null`} {
		if got, err := ParseConfig(`{"echFronts": ` + empty + `}`); err != nil || len(got.ECHFronts) != 0 {
			t.Errorf("echFronts %s = (%v, %v), want empty", empty, got.ECHFronts, err)
		}
	}
	// A config built in Go with too many names is invalid too.
	c := DefaultConfig()
	c.ECHFronts = make([]string, MaxECHFronts+1)
	if !errors.Is(c.Validate(), ErrInvalidConfig) {
		t.Error("Validate accepts 1025 echFronts")
	}
}

// checkRelayable: with fakeDns, no accepted DNS server is loopback,
// unspecified or in the /30 of fakeDns; no DoT address is loopback or
// unspecified, nor in that /30 with fakeDns; DoT mode always has a
// resolver with a valid name and 1 to 4 addresses.
func checkRelayable(t *testing.T, cfg Config) {
	t.Helper()
	if cfg.DNSUpstream == DNSUpstreamDoT && cfg.DoTServer == nil {
		t.Fatal("dot mode without a resolver")
	}
	if cfg.DNSUpstream != DNSUpstreamDoT && cfg.DNSUpstream != DNSUpstreamNetwork ||
		cfg.DNSFallback != DNSFallbackNone && cfg.DNSFallback != DNSFallbackNetwork {
		t.Fatalf("dnsUpstream %q, dnsFallback %q", cfg.DNSUpstream, cfg.DNSFallback)
	}
	if s := cfg.dotServer(); s != nil {
		if !validDoTName(s.Name) || len(s.Addrs) == 0 || len(s.Addrs) > MaxDoTAddrs || len(s.Addrs) != len(cfg.DoTServer.Addrs) {
			t.Fatalf("accepted resolver %+v", s)
		}
		for _, a := range s.Addrs {
			u := a.Unmap().WithZone("")
			if u.IsLoopback() || u.IsUnspecified() {
				t.Fatalf("accepted DoT address %v", a)
			}
			if cfg.FakeDNS != "" && netip.PrefixFrom(netip.MustParseAddr(cfg.FakeDNS), 30).Masked().Contains(u) {
				t.Fatalf("accepted DoT address %v with fakeDns %v", a, cfg.FakeDNS)
			}
		}
	}
	if cfg.FakeDNS == "" {
		return
	}
	fake := netip.MustParseAddr(cfg.FakeDNS)
	tun := netip.PrefixFrom(fake, 30).Masked()
	for _, a := range cfg.dnsServerAddrs() {
		u := a.Unmap().WithZone("")
		if u.IsLoopback() || u.IsUnspecified() || tun.Contains(u) {
			t.Fatalf("accepted DNS server %v with fakeDns %v", a, fake)
		}
	}
}
