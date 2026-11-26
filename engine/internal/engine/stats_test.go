// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"encoding/json"
	"testing"
)

// TestStatsJSONKeys pins the api.1 Stats schema (docs/ENGINE_API.md): the app
// parses these exact keys.
func TestStatsJSONKeys(t *testing.T) {
	want := []string{
		"uptimeMs", "tcpActive", "udpActive", "tcpOpened", "udpOpened",
		"bytesUp", "bytesDown", "dialErrors", "protectErrors",
		"udpDropped", "nonUnicastDropped",
	}
	var got map[string]json.Number
	if err := json.Unmarshal([]byte(Stats{}.JSON()), &got); err != nil {
		t.Fatalf("Stats.JSON() is not valid JSON: %v", err)
	}
	if len(got) != len(want) {
		t.Errorf("got %d keys, want %d: %v", len(got), len(want), got)
	}
	for _, k := range want {
		if v, ok := got[k]; !ok {
			t.Errorf("missing key %q", k)
		} else if v != "0" {
			t.Errorf("key %q = %s, want 0", k, v)
		}
	}
}

func TestStatsJSONValues(t *testing.T) {
	s := Stats{UptimeMs: 120000, BytesDown: 8388608, ProtectErrors: 1}
	var got Stats
	if err := json.Unmarshal([]byte(s.JSON()), &got); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got != s {
		t.Errorf("round trip: got %+v, want %+v", got, s)
	}
}
