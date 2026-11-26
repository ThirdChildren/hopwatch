// SPDX-License-Identifier: GPL-3.0-or-later

// Package engine holds the engine lifecycle, configuration, statistics and
// error reporting. The gomobile glue in package mobile delegates here.
package engine

import (
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"strings"
)

// Configuration limits. They are part of the api.1 contract and are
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

	// maxConfigBytes bounds the configJSON accepted by ParseConfig.
	maxConfigBytes = 64 << 10
)

// Default values used when a key is missing from configJSON.
const (
	DefaultMTU             = 1500
	DefaultLogLevel        = "warn"
	DefaultBatchIntervalMs = 500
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
// Only the keys used by api.1 are decoded; unknown keys are ignored so that
// the app can send keys meant for later API levels without breaking older
// engines.
type Config struct {
	// MTU of the TUN interface, in bytes. Range [MinMTU, MaxMTU].
	MTU int `json:"mtu"`
	// LogLevel is one of "debug", "info", "warn", "error". Case-insensitive.
	LogLevel string `json:"logLevel"`
	// BatchIntervalMs is the maximum delay before queued events are
	// delivered to the EventSink. Range [MinBatchIntervalMs, MaxBatchIntervalMs].
	BatchIntervalMs int `json:"batchIntervalMs"`
}

// DefaultConfig returns the configuration used when configJSON is empty.
func DefaultConfig() Config {
	return Config{
		MTU:             DefaultMTU,
		LogLevel:        DefaultLogLevel,
		BatchIntervalMs: DefaultBatchIntervalMs,
	}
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
	return nil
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
