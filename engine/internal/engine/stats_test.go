// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"encoding/json"
	"testing"

	"github.com/ThirdChildren/hopwatch/engine/internal/stack"
)

// TestStatsJSONKeys pins the Stats schema (docs/ENGINE_API.md): the app
// parses these exact keys. The keys of api.1 must never change.
func TestStatsJSONKeys(t *testing.T) {
	want := []string{
		// api.1
		"uptimeMs", "tcpActive", "udpActive", "tcpOpened", "udpOpened",
		"bytesUp", "bytesDown", "dialErrors", "protectErrors",
		"udpDropped", "nonUnicastDropped",
		// M1-P2 (compatible addition)
		"dialErrorsV4", "dialErrorsV6", "networkChanges", "goroutines", "goHeapBytes",
		// M1-P3 (api.2)
		"flowsOpened", "uidUnknown", "eventsDropped",
		// M1-P5a (api.2)
		"dnsQueries", "dnsFailures", "dnsRejected", "echPublicNames", "udpFailedDropped",
		"udpNegEntries",
		// M1-P5c (api.2)
		"dotQueries", "dotFailures", "dotHandshakes", "dnsFallbacks",
		// M1-P5b (api.2)
		"dnsCacheEntries", "dnsOverload", "dnsMalformed", "dnsPassive",
	}
	// The only non-integer keys: dialErrorsBy, geo (M1-P6), dotState
	// (M1-P5c, "off" in an empty snapshot).
	objects := map[string]string{
		"dialErrorsBy": "",
		"geo":          `{"country":false,"asn":false}`,
		"dotState":     `"off"`,
	}
	wantBy := []string{"refused", "timeout", "unreachable", "permission", "other"}
	var got map[string]json.RawMessage
	if err := json.Unmarshal([]byte(Stats{}.JSON()), &got); err != nil {
		t.Fatalf("Stats.JSON() is not valid JSON: %v", err)
	}
	if len(got) != len(want)+len(objects) {
		t.Errorf("got %d keys, want %d: %s", len(got), len(want)+len(objects), Stats{}.JSON())
	}
	for k, v := range objects {
		if g, ok := got[k]; !ok || (v != "" && string(g) != v) {
			t.Errorf("key %q = %s (present %v), want %s", k, g, ok, v)
		}
	}
	for _, k := range want {
		if v, ok := got[k]; !ok {
			t.Errorf("missing key %q", k)
		} else if string(v) != "0" {
			t.Errorf("key %q = %s, want 0", k, v)
		}
	}
	var by map[string]json.Number
	if err := json.Unmarshal(got["dialErrorsBy"], &by); err != nil {
		t.Fatalf("dialErrorsBy = %s: %v", got["dialErrorsBy"], err)
	}
	if len(by) != len(wantBy) {
		t.Errorf("dialErrorsBy has %d keys, want %d: %v", len(by), len(wantBy), by)
	}
	for i, k := range wantBy {
		if v, ok := by[k]; !ok || v != "0" {
			t.Errorf("dialErrorsBy[%q] = %q (present %v), want 0", k, v, ok)
		}
		// The JSON keys follow the class names of the stack.
		if name := stack.DialErrorClass(i).String(); name != k {
			t.Errorf("class %d is %q in the stack, %q in Stats", i, name, k)
		}
	}
}

func TestStatsJSONValues(t *testing.T) {
	s := Stats{
		UptimeMs: 120000, BytesDown: 8388608, ProtectErrors: 1,
		DialErrors: 4, DialErrorsV6: 4, DialErrorsBy: DialErrorsBy{Unreachable: 3, Permission: 1},
		NetworkChanges: 1, Goroutines: 57, GoHeapBytes: 7340032,
		FlowsOpened: 534, UIDUnknown: 2, EventsDropped: 1,
		DoTState: "failing", DoTQueries: 305, DoTFailures: 1, DoTHandshakes: 4, DNSFallbacks: 2,
		Geo: GeoLoaded{Country: true},
	}
	var got Stats
	if err := json.Unmarshal([]byte(s.JSON()), &got); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got != s {
		t.Errorf("round trip: got %+v, want %+v", got, s)
	}
}

func TestDialErrorsByFromCounters(t *testing.T) {
	var c stack.Counters
	for cl, n := range []int64{1, 2, 3, 4, 5} {
		c.DialErrorsBy[cl].Store(n)
	}
	want := DialErrorsBy{Refused: 1, Timeout: 2, Unreachable: 3, Permission: 4, Other: 5}
	if got := dialErrorsBy(&c); got != want {
		t.Errorf("dialErrorsBy = %+v, want %+v", got, want)
	}
}

func TestReadRuntime(t *testing.T) {
	g, heap := readRuntime()
	if g < 1 {
		t.Errorf("goroutines = %d, want >= 1", g)
	}
	if heap <= 0 {
		t.Errorf("heap bytes = %d, want > 0", heap)
	}
}

func BenchmarkStats(b *testing.B) {
	e := &Engine{}
	b.ReportAllocs()
	for b.Loop() {
		_ = e.Stats().JSON()
	}
}
