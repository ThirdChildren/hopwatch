// SPDX-License-Identifier: GPL-3.0-or-later

// Package engine holds the engine lifecycle, configuration, statistics and
// error reporting. The gomobile glue in package mobile delegates here.
package engine

import (
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"slices"
	"strings"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
)

// Configuration limits. They are part of the api.2 contract and are
// documented in docs/ENGINE_API.md.
const (
	// MinMTU is the IPv6 minimum link MTU (RFC 8200).
	MinMTU = 1280
	// MaxMTU is the largest MTU accepted for the TUN interface.
	MaxMTU = 9000

	// MinBatchIntervalMs and MaxBatchIntervalMs bound the event batching
	// period. Shorter periods cost battery, longer ones make the UI lag.
	MinBatchIntervalMs = 50
	MaxBatchIntervalMs = 10_000

	// MinFlowUpdateIntervalMs and MaxFlowUpdateIntervalMs bound the period
	// of the flow_update events.
	MinFlowUpdateIntervalMs = 1000
	MaxFlowUpdateIntervalMs = 60_000

	// MaxDNSServers bounds dnsServers.
	MaxDNSServers = 8
	// maxZoneLen bounds the %zone of an IPv6 DNS server (an interface name
	// or a numeric scope).
	maxZoneLen = 64
	// MaxDoTAddrs bounds dotServer.addrs; MaxDoTNameLen its name.
	MaxDoTAddrs   = 4
	MaxDoTNameLen = 253
	// MaxECHFronts bounds echFronts (ADR-075).
	MaxECHFronts = dns.MaxConfiguredFronts

	// maxConfigBytes bounds the configJSON accepted by ParseConfig.
	maxConfigBytes = 64 << 10
)

// Default values used when a key is missing from configJSON.
const (
	DefaultMTU             = 1500
	DefaultLogLevel        = "warn"
	DefaultBatchIntervalMs = 500
	// DefaultFlowUpdateIntervalMs matches flow.DefaultUpdateInterval.
	DefaultFlowUpdateIntervalMs = 5000
	DefaultDNSUpstream          = DNSUpstreamNetwork
	DefaultDNSFallback          = DNSFallbackNone
)

// Values of dnsUpstream and dnsFallback (ADR-039, ADR-051).
const (
	// DNSUpstreamNetwork relays the queries of the fake DNS in clear text
	// to dnsServers.
	DNSUpstreamNetwork = "network"
	// DNSUpstreamDoT sends them over DNS over TLS to dotServer.
	DNSUpstreamDoT = "dot"
	// DNSFallbackNone answers SERVFAIL when DoT fails (never clear text).
	DNSFallbackNone = "none"
	// DNSFallbackNetwork sends a query that failed over DoT in clear text
	// to dnsServers.
	DNSFallbackNetwork = "network"
)

// ErrInvalidConfig is wrapped by every validation error returned by
// ParseConfig, so callers can test for it with errors.Is.
var ErrInvalidConfig = errors.New("invalid config")

// logLevels maps the accepted logLevel values to slog levels.
var logLevels = map[string]slog.Level{
	"debug": slog.LevelDebug,
	"info":  slog.LevelInfo,
	"warn":  slog.LevelWarn,
	"error": slog.LevelError,
}

// Config is the engine configuration decoded from configJSON.
//
// Only the keys of api.2 known to this engine are decoded; unknown keys are
// ignored so that the app can send keys meant for later steps or API
// levels.
type Config struct {
	// MTU of the TUN interface, in bytes. Range [MinMTU, MaxMTU].
	MTU int `json:"mtu"`
	// LogLevel is one of "debug", "info", "warn", "error". Case-insensitive.
	LogLevel string `json:"logLevel"`
	// BatchIntervalMs is the maximum delay before queued events are
	// delivered to the EventSink. Range [MinBatchIntervalMs, MaxBatchIntervalMs].
	BatchIntervalMs int `json:"batchIntervalMs"`
	// FakeDNS is the IPv4 literal of the fake DNS server announced with
	// addDnsServer, or "" (interception off, ADR-039).
	FakeDNS string `json:"fakeDns"`
	// DNSServers are the DNS servers of the underlying network: up to
	// MaxDNSServers IP literals (IPv6 with an optional %zone), port 53
	// implied; the fake DNS relays the queries to them. Changed with
	// UpdateConfig.
	DNSServers []string `json:"dnsServers"`
	// DNSUpstream is how the fake DNS forwards the queries:
	// DNSUpstreamNetwork or DNSUpstreamDoT. Changed with UpdateConfig.
	DNSUpstream string `json:"dnsUpstream"`
	// DoTServer is the DoT resolver, required with DNSUpstreamDoT, allowed
	// (and unused) otherwise. Changed with UpdateConfig.
	DoTServer *DoTServerConfig `json:"dotServer"`
	// DNSFallback is what happens to a query that failed over DoT:
	// DNSFallbackNone (SERVFAIL) or DNSFallbackNetwork (clear text to
	// DNSServers). Changed with UpdateConfig.
	DNSFallback string `json:"dnsFallback"`
	// FlowUpdateIntervalMs is the minimum period of the flow_update events
	// of a flow. Range [MinFlowUpdateIntervalMs, MaxFlowUpdateIntervalMs];
	// changed with UpdateConfig.
	FlowUpdateIntervalMs int `json:"flowUpdateIntervalMs"`
	// ECHFronts are the ECH public names learnt in the previous runs
	// (ADR-075): up to MaxECHFronts names, known ECH fronts for the whole
	// run (no expiry, never evicted), with the fake DNS off too. Names that
	// are not valid host names (ADR-067) are dropped by ParseConfig, the
	// others kept in lower case. Not changed by UpdateConfig.
	ECHFronts []string `json:"echFronts"`
}

// DoTServerConfig is the dotServer key: the TLS name of the resolver (its
// certificate must match it) and 1 to MaxDoTAddrs IP literals, port 853
// implied (ADR-051).
type DoTServerConfig struct {
	Name  string   `json:"name"`
	Addrs []string `json:"addrs"`
}

func (d *DoTServerConfig) clone() *DoTServerConfig {
	if d == nil {
		return nil
	}
	return &DoTServerConfig{Name: d.Name, Addrs: slices.Clone(d.Addrs)}
}

func (d *DoTServerConfig) equal(o *DoTServerConfig) bool {
	if d == nil || o == nil {
		return d == o
	}
	return d.Name == o.Name && slices.Equal(d.Addrs, o.Addrs)
}

// normalized returns a copy of d with its name in lower case (TLS names
// are case-insensitive).
func (d *DoTServerConfig) normalized() *DoTServerConfig {
	n := d.clone()
	if n != nil {
		n.Name = strings.ToLower(n.Name)
	}
	return n
}

// DefaultConfig returns the configuration used when configJSON is empty.
func DefaultConfig() Config {
	return Config{
		MTU:                  DefaultMTU,
		LogLevel:             DefaultLogLevel,
		BatchIntervalMs:      DefaultBatchIntervalMs,
		DNSUpstream:          DefaultDNSUpstream,
		DNSFallback:          DefaultDNSFallback,
		FlowUpdateIntervalMs: DefaultFlowUpdateIntervalMs,
	}
}

// Equal reports whether c and o hold the same values (Config has slices,
// so it is not comparable with ==). A nil and an empty DNSServers are equal.
func (c Config) Equal(o Config) bool {
	return c.MTU == o.MTU && c.LogLevel == o.LogLevel && c.BatchIntervalMs == o.BatchIntervalMs &&
		c.FakeDNS == o.FakeDNS && slices.Equal(c.DNSServers, o.DNSServers) &&
		c.DNSUpstream == o.DNSUpstream && c.DoTServer.equal(o.DoTServer) && c.DNSFallback == o.DNSFallback &&
		c.FlowUpdateIntervalMs == o.FlowUpdateIntervalMs && slices.Equal(c.ECHFronts, o.ECHFronts)
}

// clone returns a deep copy of c.
func (c Config) clone() Config {
	c.DNSServers = slices.Clone(c.DNSServers)
	c.DoTServer = c.DoTServer.clone()
	c.ECHFronts = slices.Clone(c.ECHFronts)
	return c
}

// ParseConfig decodes and validates configJSON. Missing keys take their
// default value, unknown keys are ignored. An empty (or whitespace-only)
// string, "{}" and "null" all yield DefaultConfig.
//
// Error messages never echo the input, which may come from user settings.
func ParseConfig(configJSON string) (Config, error) {
	cfg := DefaultConfig()
	if len(configJSON) > maxConfigBytes {
		return Config{}, fmt.Errorf("%w: larger than %d bytes", ErrInvalidConfig, maxConfigBytes)
	}
	if strings.TrimSpace(configJSON) == "" {
		return cfg, nil
	}
	if err := json.Unmarshal([]byte(configJSON), &cfg); err != nil {
		return Config{}, fmt.Errorf("%w: %s", ErrInvalidConfig, describeJSONError(err))
	}
	cfg.LogLevel = strings.ToLower(strings.TrimSpace(cfg.LogLevel))
	cfg.DoTServer = cfg.DoTServer.normalized()
	if len(cfg.ECHFronts) > MaxECHFronts {
		return Config{}, fmt.Errorf("%w: echFronts has more than %d entries", ErrInvalidConfig, MaxECHFronts)
	}
	// Invalid names are dropped, not an error: names stored by an older
	// app must never keep the VPN from starting (ADR-075).
	cfg.ECHFronts = dns.NormalizeFronts(cfg.ECHFronts)
	if err := cfg.Validate(); err != nil {
		return Config{}, err
	}
	return cfg, nil
}

// configUpdate holds the keys accepted by UpdateConfig. A missing key, or
// a key set to null, keeps the current value.
type configUpdate struct {
	DNSServers           *[]string        `json:"dnsServers"`
	DNSUpstream          *string          `json:"dnsUpstream"`
	DoTServer            *DoTServerConfig `json:"dotServer"`
	DNSFallback          *string          `json:"dnsFallback"`
	FlowUpdateIntervalMs *int             `json:"flowUpdateIntervalMs"`
}

// ApplyUpdate decodes configJSON as an UpdateConfig request and returns c
// with the accepted keys (dnsServers, dnsUpstream, dotServer, dnsFallback,
// flowUpdateIntervalMs) applied; other keys are ignored. On any error c is
// returned unchanged with an error wrapping ErrInvalidConfig.
func (c Config) ApplyUpdate(configJSON string) (Config, error) {
	if len(configJSON) > maxConfigBytes {
		return c, fmt.Errorf("%w: larger than %d bytes", ErrInvalidConfig, maxConfigBytes)
	}
	if strings.TrimSpace(configJSON) == "" {
		return c, nil
	}
	var u configUpdate
	if err := json.Unmarshal([]byte(configJSON), &u); err != nil {
		return c, fmt.Errorf("%w: %s", ErrInvalidConfig, describeJSONError(err))
	}
	next := c.clone()
	if u.DNSServers != nil {
		next.DNSServers = slices.Clone(*u.DNSServers)
	}
	if u.DNSUpstream != nil {
		next.DNSUpstream = *u.DNSUpstream
	}
	if u.DoTServer != nil {
		next.DoTServer = u.DoTServer.normalized()
	}
	if u.DNSFallback != nil {
		next.DNSFallback = *u.DNSFallback
	}
	if u.FlowUpdateIntervalMs != nil {
		next.FlowUpdateIntervalMs = *u.FlowUpdateIntervalMs
	}
	if err := next.Validate(); err != nil {
		return c, err
	}
	return next, nil
}

// Validate checks that every field is within its documented range.
func (c Config) Validate() error {
	if c.MTU < MinMTU || c.MTU > MaxMTU {
		return fmt.Errorf("%w: mtu %d outside [%d, %d]", ErrInvalidConfig, c.MTU, MinMTU, MaxMTU)
	}
	if _, ok := logLevels[c.LogLevel]; !ok {
		return fmt.Errorf("%w: logLevel must be one of debug, info, warn, error", ErrInvalidConfig)
	}
	if c.BatchIntervalMs < MinBatchIntervalMs || c.BatchIntervalMs > MaxBatchIntervalMs {
		return fmt.Errorf("%w: batchIntervalMs %d outside [%d, %d]",
			ErrInvalidConfig, c.BatchIntervalMs, MinBatchIntervalMs, MaxBatchIntervalMs)
	}
	if c.FlowUpdateIntervalMs < MinFlowUpdateIntervalMs || c.FlowUpdateIntervalMs > MaxFlowUpdateIntervalMs {
		return fmt.Errorf("%w: flowUpdateIntervalMs %d outside [%d, %d]",
			ErrInvalidConfig, c.FlowUpdateIntervalMs, MinFlowUpdateIntervalMs, MaxFlowUpdateIntervalMs)
	}
	if c.FakeDNS != "" {
		if _, err := ParseFakeDNS(c.FakeDNS); err != nil {
			return err
		}
	}
	if len(c.ECHFronts) > MaxECHFronts {
		return fmt.Errorf("%w: echFronts has more than %d entries", ErrInvalidConfig, MaxECHFronts)
	}
	if len(c.DNSServers) > MaxDNSServers {
		return fmt.Errorf("%w: dnsServers has more than %d entries", ErrInvalidConfig, MaxDNSServers)
	}
	var tun netip.Prefix
	if c.FakeDNS != "" {
		fake, _ := ParseFakeDNS(c.FakeDNS) // checked above
		tun = netip.PrefixFrom(fake, fakeDNSPrefixLen).Masked()
	}
	for i, s := range c.DNSServers {
		a, err := ParseDNSServer(s)
		if err != nil {
			return fmt.Errorf("dnsServers[%d]: %w", i, err)
		}
		if tun.IsValid() && !relayableDNSServer(a, tun) {
			return fmt.Errorf("dnsServers[%d]: %w: with fakeDns, entries must not be loopback nor in the TUN subnets", i, ErrInvalidConfig)
		}
	}
	return c.validateDoT(tun)
}

// validateDoT checks dnsUpstream, dnsFallback and dotServer. The addresses
// of the DoT resolver follow the rules of dnsServers (ADR-071 point 7: the
// fake DNS is never among its own upstreams) and are never loopback, even
// without fakeDns.
func (c Config) validateDoT(tun netip.Prefix) error {
	switch c.DNSUpstream {
	case DNSUpstreamNetwork, DNSUpstreamDoT:
	default:
		return fmt.Errorf("%w: dnsUpstream must be network or dot", ErrInvalidConfig)
	}
	switch c.DNSFallback {
	case DNSFallbackNone, DNSFallbackNetwork:
	default:
		return fmt.Errorf("%w: dnsFallback must be none or network", ErrInvalidConfig)
	}
	if c.DoTServer == nil {
		if c.DNSUpstream == DNSUpstreamDoT {
			return fmt.Errorf("%w: dnsUpstream dot requires dotServer", ErrInvalidConfig)
		}
		return nil
	}
	if !validDoTName(c.DoTServer.Name) {
		return fmt.Errorf("%w: dotServer.name must be a host name of 1 to %d characters", ErrInvalidConfig, MaxDoTNameLen)
	}
	if n := len(c.DoTServer.Addrs); n == 0 || n > MaxDoTAddrs {
		return fmt.Errorf("%w: dotServer.addrs must hold 1 to %d entries", ErrInvalidConfig, MaxDoTAddrs)
	}
	for i, s := range c.DoTServer.Addrs {
		a, err := ParseDNSServer(s)
		if err != nil {
			return fmt.Errorf("dotServer.addrs[%d]: %w", i, err)
		}
		if a.Unmap().IsLoopback() || tun.IsValid() && !relayableDNSServer(a, tun) {
			return fmt.Errorf("dotServer.addrs[%d]: %w: entries must not be loopback nor in the TUN subnets", i, ErrInvalidConfig)
		}
	}
	return nil
}

// validDoTName reports whether s is a host name usable as a TLS server
// name: 1 to MaxDoTNameLen characters, dot-separated labels of 1 to 63
// letters, digits and hyphens (not at either end of a label), no trailing
// dot, and not an IP literal (the last label is not all digits).
func validDoTName(s string) bool {
	if len(s) == 0 || len(s) > MaxDoTNameLen {
		return false
	}
	labels := strings.Split(s, ".")
	for _, l := range labels {
		if len(l) == 0 || len(l) > 63 || l[0] == '-' || l[len(l)-1] == '-' {
			return false
		}
		for i := 0; i < len(l); i++ {
			c := l[i]
			if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-') {
				return false
			}
		}
	}
	return strings.Trim(labels[len(labels)-1], "0123456789") != ""
}

// fakeDNSPrefixLen is the prefix of the TUN subnet that holds fakeDns (the
// /30 of HopVpnService: the app address and the fake DNS).
const fakeDNSPrefixLen = 30

// tunIPv6 is the IPv6 subnet of the TUN (the fixed ULA /126 of the app
// address in TunConfig.kt, fd00:6877::1/126). It holds no DNS server: an
// address in it would reach the TUN or nothing (privacy review of P7b,
// L9; Kotlin filters the same subnet, ADR-088 point 5).
var tunIPv6 = netip.MustParsePrefix("fd00:6877::/126")

// relayableDNSServer reports whether the relay of the fake DNS may send
// queries to a: never to itself (fakeDns or any address of its TUN
// subnet, the IPv4 /30 tun or the IPv6 /126 tunIPv6, which would loop
// through the TUN or reach nothing) nor to a loopback or unspecified
// address (a resolver of the phone outside the VPN, or the relay itself).
func relayableDNSServer(a netip.Addr, tun netip.Prefix) bool {
	a = a.Unmap().WithZone("")
	return !a.IsLoopback() && !a.IsUnspecified() && !tun.Contains(a) && !tunIPv6.Contains(a)
}

// ParseFakeDNS parses the fakeDns value: a unicast IPv4 literal. Error
// messages do not echo the value. With fakeDns set, dnsServers may not
// contain fakeDns nor any address of its /30 (Validate): if the DNS server
// of the real network uses that address or subnet, Kotlin must pick
// another fakeDns (and TUN subnet).
func ParseFakeDNS(s string) (netip.Addr, error) {
	a, err := netip.ParseAddr(s)
	if err != nil || !a.Is4() || !a.IsGlobalUnicast() {
		return netip.Addr{}, fmt.Errorf("%w: fakeDns must be a unicast IPv4 literal", ErrInvalidConfig)
	}
	return a, nil
}

// ParseDNSServer parses one dnsServers entry: an IP literal, IPv6 with an
// optional %zone. Unspecified, multicast and broadcast addresses are
// rejected. Error messages do not echo the value.
func ParseDNSServer(s string) (netip.Addr, error) {
	a, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Addr{}, fmt.Errorf("%w: dnsServers entries must be IP literals", ErrInvalidConfig)
	}
	if len(a.Zone()) > maxZoneLen || a.Is4In6() && a.Zone() != "" {
		return netip.Addr{}, fmt.Errorf("%w: invalid zone in a dnsServers entry", ErrInvalidConfig)
	}
	// WithZone(""): netip compares the zone in IsUnspecified, so "::%x"
	// would pass as a unicast address.
	if a.WithZone("").IsUnspecified() || a.IsMulticast() || a == netip.AddrFrom4([4]byte{255, 255, 255, 255}) {
		return netip.Addr{}, fmt.Errorf("%w: dnsServers entries must be unicast addresses", ErrInvalidConfig)
	}
	return a, nil
}

// dotServer returns the DoT resolver of a validated Config, nil if none;
// invalid addresses (impossible after Validate) are skipped.
func (c Config) dotServer() *dns.DoTServer {
	if c.DoTServer == nil {
		return nil
	}
	s := &dns.DoTServer{Name: strings.ToLower(c.DoTServer.Name)}
	for _, a := range c.DoTServer.Addrs {
		if p, err := ParseDNSServer(a); err == nil {
			s.Addrs = append(s.Addrs, p.Unmap())
		}
	}
	return s
}

// dnsServerAddrs returns the parsed DNSServers of a validated Config;
// invalid entries (impossible after Validate) are skipped.
func (c Config) dnsServerAddrs() []netip.Addr {
	out := make([]netip.Addr, 0, len(c.DNSServers))
	for _, s := range c.DNSServers {
		if a, err := ParseDNSServer(s); err == nil {
			out = append(out, a)
		}
	}
	return out
}

// SlogLevel returns the slog level matching LogLevel. It assumes a validated
// Config and falls back to warn otherwise.
func (c Config) SlogLevel() slog.Level {
	if l, ok := logLevels[c.LogLevel]; ok {
		return l
	}
	return slog.LevelWarn
}

// describeJSONError turns a decoding error into a short message that does
// not include the offending input value.
func describeJSONError(err error) string {
	var syntaxErr *json.SyntaxError
	var typeErr *json.UnmarshalTypeError
	switch {
	case errors.As(err, &syntaxErr):
		return fmt.Sprintf("malformed JSON at offset %d", syntaxErr.Offset)
	case errors.As(err, &typeErr):
		if typeErr.Field != "" {
			return fmt.Sprintf("key %q has the wrong type", typeErr.Field)
		}
		return "top-level value must be a JSON object"
	default:
		return "malformed JSON"
	}
}
