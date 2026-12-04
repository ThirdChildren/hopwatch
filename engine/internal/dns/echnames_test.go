// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

var testKey = bytes.Repeat([]byte{0x42}, 32)

func cfg(name string) []byte { return dnsfake.ECHConfig(dnsfake.ECHVersion, testKey, name) }

func publicNames(b []byte) []string {
	var out []string
	ParseECHConfigList(b, func(n string) { out = append(out, n) })
	return out
}

func TestParseECHConfigList(t *testing.T) {
	two := dnsfake.ECHConfigList(cfg("cover.example"), cfg("Other.Example."))
	unknown := dnsfake.ECHConfigList(dnsfake.ECHConfig(0xfe0c, testKey, "draft.example"), cfg("cover.example"))
	// A 0xfe0d config whose contents are malformed (cipher suites of 3
	// bytes) is skipped with its length; the next one is read.
	bad := cfg("bad.example")
	bad[4+1+2+2+32+1] = 3
	skipped := dnsfake.ECHConfigList(bad, cfg("cover.example"))
	truncated := two[:len(two)-5]
	longer := append(slices.Clone(two), 0)
	many := make([][]byte, 20)
	for i := range many {
		many[i] = cfg(fmt.Sprintf("n%d.example", i))
	}
	for _, tc := range []struct {
		name string
		in   []byte
		want []string
	}{
		{"one", dnsfake.ECHConfigList(cfg("cover.example")), []string{"cover.example"}},
		{"two, lower case, no trailing dot", two, []string{"cover.example", "other.example"}},
		{"unknown version skipped", unknown, []string{"cover.example"}},
		{"malformed config skipped", skipped, []string{"cover.example"}},
		{"invalid name", dnsfake.ECHConfigList(cfg("bad name"), cfg("192.0.2.1"), cfg("ok.example")), []string{"ok.example"}},
		{"truncated list", truncated, nil},
		{"trailing byte", longer, nil},
		{"empty", nil, nil},
		{"short", []byte{0}, nil},
		{"at most 16 configs", dnsfake.ECHConfigList(many...), func() []string {
			var w []string
			for i := range maxECHConfigs {
				w = append(w, fmt.Sprintf("n%d.example", i))
			}
			return w
		}()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := publicNames(tc.in); !slices.Equal(got, tc.want) {
				t.Errorf("got %q, want %q", got, tc.want)
			}
		})
	}
}

// fakeClock is a settable clock.
type fakeClock struct {
	mu sync.Mutex
	t  time.Time
}

func newFakeClock() *fakeClock { return &fakeClock{t: time.Unix(1_800_000_000, 0)} }

func (c *fakeClock) now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *fakeClock) advance(d time.Duration) {
	c.mu.Lock()
	c.t = c.t.Add(d)
	c.mu.Unlock()
}

func TestECHNamesExpiry(t *testing.T) {
	clk := newFakeClock()
	s := NewECHNames(0, clk.now)
	s.Add("short.example", 5)    // max(5 s, 60 s) + 1 h
	s.Add("long.example", 7200)  // 2 h + 1 h
	s.Add("bumped.example", 10)  // 60 s + 1 h ...
	s.Add("bumped.example", 600) // ... extended to 10 min + 1 h
	s.Add("bumped.example", 1)   // an earlier expiry does not shorten it
	if !s.Contains("short.example") || !s.Contains("long.example") || s.Contains("missing.example") {
		t.Fatal("names just added")
	}
	clk.advance(time.Hour + 59*time.Second)
	if !s.Contains("short.example") {
		t.Error("expired before max(TTL, 60 s) + 1 h")
	}
	clk.advance(time.Second)
	if s.Contains("short.example") {
		t.Error("not expired at max(TTL, 60 s) + 1 h")
	}
	if s.Len() != 2 {
		t.Errorf("Len = %d after the lazy removal, want 2", s.Len())
	}
	if !s.Contains("bumped.example") {
		t.Error("the refreshed TTL was not kept")
	}
	clk.advance(10 * time.Minute)
	if s.Contains("bumped.example") || !s.Contains("long.example") {
		t.Error("wrong expiry after refresh")
	}
	clk.advance(2 * time.Hour)
	if s.Contains("long.example") {
		t.Error("long TTL not honoured")
	}

	// The TTL is capped at one day (plus the hour of grace).
	s.Add("forever.example", 0xffffffff)
	clk.advance(25*time.Hour - time.Second)
	if !s.Contains("forever.example") {
		t.Error("expired before 24 h + 1 h")
	}
	clk.advance(time.Second)
	if s.Contains("forever.example") {
		t.Error("TTL 0xffffffff not capped at 24 h + 1 h")
	}
}

// TestECHNamesLimit: the set never holds more than its limit; the least
// recently used name (a lookup counts as a use) goes first, and expired
// names are dropped before live ones.
func TestECHNamesLimit(t *testing.T) {
	clk := newFakeClock()
	s := NewECHNames(3, clk.now)
	s.Add("a.example", 3600)
	s.Add("b.example", 3600)
	s.Add("c.example", 3600)
	s.Contains("a.example") // a is now the most recently used
	s.Add("d.example", 3600)
	if s.Len() != 3 || s.Contains("b.example") || !s.Contains("a.example") || !s.Contains("d.example") {
		t.Fatalf("LRU eviction: len %d", s.Len())
	}
	for i := range 1000 {
		s.Add(fmt.Sprintf("n%d.example", i), 60)
		if s.Len() > 3 {
			t.Fatalf("Len = %d", s.Len())
		}
	}
	d := NewECHNames(0, nil)
	for i := range DefaultMaxECHNames + 10 {
		d.Add(fmt.Sprintf("n%d.example", i), 60)
	}
	if d.Len() != DefaultMaxECHNames {
		t.Errorf("default limit: Len = %d", d.Len())
	}
	var nilSet *ECHNames
	nilSet.Add("x.example", 1)
	if nilSet.Contains("x.example") || nilSet.Len() != 0 {
		t.Error("nil set")
	}
}

func BenchmarkECHNamesContains(b *testing.B) {
	s := NewECHNames(0, nil)
	for i := range DefaultMaxECHNames {
		s.Add(fmt.Sprintf("n%d.example", i), 3600)
	}
	b.ReportAllocs()
	for i := 0; b.Loop(); i++ {
		s.Contains("n512.example")
	}
}

// fuzzSeeds are the seeds of FuzzParseECHConfigList, also written to
// testdata/fuzz/FuzzParseECHConfigList by TestWriteFuzzSeeds.
func fuzzSeeds() [][]byte {
	two := dnsfake.ECHConfigList(cfg("cover.example"), cfg("other.example"))
	return [][]byte{
		dnsfake.ECHConfigList(cfg("cover.example")),
		two,
		dnsfake.ECHConfigList(dnsfake.ECHConfig(0xfe0c, testKey, "draft.example"), cfg("cover.example")),
		two[:len(two)-3],
		binary.BigEndian.AppendUint16(nil, 0xffff),
	}
}

// FuzzParseECHConfigList: the parser never panics and only returns valid
// names, at most maxECHConfigs per list. Seeds in
// testdata/fuzz/FuzzParseECHConfigList (regenerate with
// HOPWATCH_WRITE_FUZZ_SEEDS=1 go test -run TestWriteFuzzSeeds).
func FuzzParseECHConfigList(f *testing.F) {
	for _, s := range fuzzSeeds() {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		names := publicNames(data)
		if len(names) > maxECHConfigs {
			t.Fatalf("%d names", len(names))
		}
		for _, n := range names {
			if v, ok := sniff.HostName([]byte(n)); !ok || v != n {
				t.Fatalf("invalid name %q", n)
			}
		}
	})
}

// TestWriteFuzzSeeds writes the seeds of FuzzParseECHConfigList in the
// corpus format of go test (only with HOPWATCH_WRITE_FUZZ_SEEDS=1).
func TestWriteFuzzSeeds(t *testing.T) {
	if os.Getenv("HOPWATCH_WRITE_FUZZ_SEEDS") != "1" {
		t.Skip("set HOPWATCH_WRITE_FUZZ_SEEDS=1 to rewrite the seeds")
	}
	dir := filepath.Join("testdata", "fuzz", "FuzzParseECHConfigList")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for i, s := range fuzzSeeds() {
		body := fmt.Sprintf("go test fuzz v1\n[]byte(%q)\n", s)
		if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("seed-%d", i)), []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}
