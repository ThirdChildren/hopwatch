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
// levels (dnsUpstream, dotServer and dnsFallback arrive in M1-P5c).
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
	// FlowUpdateIntervalMs is the minimum period of the flow_update events
	// of a flow. Range [MinFlowUpdateIntervalMs, MaxFlowUpdateIntervalMs];
	// changed with UpdateConfig.
	FlowUpdateIntervalMs int `json:"flowUpdateIntervalMs"`
}

// DefaultConfig returns the configuration used when configJSON is empty.
func DefaultConfig() Config {
	return Config{
		MTU:                  DefaultMTU,
		LogLevel:             DefaultLogLevel,
		BatchIntervalMs:      DefaultBatchIntervalMs,
		FlowUpdateIntervalMs: DefaultFlowUpdateIntervalMs,
	}
}

// Equal reports whether c and o hold the same values (Config has a slice,
// so it is not comparable with ==). A nil and an empty DNSServers are equal.
func (c Config) Equal(o Config) bool {
	return c.MTU == o.MTU && c.LogLevel == o.LogLevel && c.BatchIntervalMs == o.BatchIntervalMs &&
		c.FakeDNS == o.FakeDNS && slices.Equal(c.DNSServers, o.DNSServers) &&
		c.FlowUpdateIntervalMs == o.FlowUpdateIntervalMs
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
	if err := cfg.Validate(); err != nil {
		return Config{}, err
	}
	return cfg, nil
}

// configUpdate holds the keys accepted by UpdateConfig. A missing key, or
// a key set to null, keeps the current value.
type configUpdate struct {
	DNSServers           *[]string `json:"dnsServers"`
	FlowUpdateIntervalMs *int      `json:"flowUpdateIntervalMs"`
}

// ApplyUpdate decodes configJSON as an UpdateConfig request and returns c
// with the accepted keys (dnsServers, flowUpdateIntervalMs) applied; other
// keys are ignored. On any error c is returned unchanged with an error
// wrapping ErrInvalidConfig. dnsUpstream, dotServer and dnsFallback are
// accepted from M1-P5c; until then they are ignored like unknown keys.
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
	next := c
	if u.DNSServers != nil {
		next.DNSServers = slices.Clone(*u.DNSServers)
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
			return fmt.Errorf("dnsServers[%d]: %w: with fakeDns, entries must not be loopback nor in the TUN subnet of fakeDns", i, ErrInvalidConfig)
		}
	}
	return nil
}

// fakeDNSPrefixLen is the prefix of the TUN subnet that holds fakeDns (the
// /30 of HopVpnService: the app address and the fake DNS).
const fakeDNSPrefixLen = 30

// relayableDNSServer reports whether the relay of the fake DNS may send
// queries to a: never to itself (fakeDns or any address of its TUN
// subnet, which would loop through the TUN or reach nothing) nor to a
// loopback or unspecified address (a resolver of the phone outside the
// VPN, or the relay itself).
func relayableDNSServer(a netip.Addr, tun netip.Prefix) bool {
	a = a.Unmap()
	return !a.IsLoopback() && !a.IsUnspecified() && !tun.Contains(a.WithZone(""))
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
	if a.IsUnspecified() || a.IsMulticast() || a == netip.AddrFrom4([4]byte{255, 255, 255, 255}) {
		return netip.Addr{}, fmt.Errorf("%w: dnsServers entries must be unicast addresses", ErrInvalidConfig)
	}
	return a, nil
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
