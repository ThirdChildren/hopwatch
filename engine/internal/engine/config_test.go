// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"errors"
	"log/slog"
	"strings"
	"testing"

	"go.uber.org/goleak"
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
		if got != DefaultConfig() {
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
	want := Config{MTU: 1400, LogLevel: "debug", BatchIntervalMs: 250}
	if got != want {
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
	if got != want {
		t.Errorf("got %+v, want %+v", got, want)
	}
}

func TestParseConfigNullValueKeepsDefault(t *testing.T) {
	got, err := ParseConfig(`{"mtu": null, "logLevel": null}`)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got != DefaultConfig() {
		t.Errorf("got %+v, want defaults", got)
	}
}

func TestParseConfigIgnoresUnknownKeys(t *testing.T) {
	// The full example from docs/ENGINE_API.md, including keys that belong to
	// later API levels, must be accepted by an api.1 engine.
	in := `{
	  "dnsUpstream": "system|1.1.1.1|9.9.9.9|doh:https://dns.quad9.net/dns-query",
	  "fakeDns": "10.111.222.2",
	  "mtu": 1500,
	  "probes": { "passiveRtt": true, "activeRtt": false, "traceroute": "off|manual|auto", "allowDirectWithUpstream": false },
	  "flowUpdateIntervalMs": 5000,
	  "batchIntervalMs": 500,
	  "logLevel": "warn",
	  "someFutureKey": [1, 2, {"x": null}]
	}`
	got, err := ParseConfig(in)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got != DefaultConfig() {
		t.Errorf("got %+v, want %+v", got, DefaultConfig())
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
	f.Add(`{}`)
	f.Add(`[`)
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
	})
}
