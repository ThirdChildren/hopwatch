// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"fmt"
	"strings"
	"testing"
)

// TestCuratedFronts: the embedded table validates (every entry with an
// https source, an ISO verifiedOn and a valid name) and holds the
// Cloudflare front; an incomplete or invalid entry fails the table.
func TestCuratedFronts(t *testing.T) {
	list, err := parseCurated(curatedJSON)
	if err != nil {
		t.Fatalf("echfronts.json: %v", err)
	}
	want := CuratedFront{Name: "cloudflare-ech.com", Operator: "Cloudflare",
		Source: "https://developers.cloudflare.com/ssl/edge-certificates/ech/", VerifiedOn: "2026-12-04"}
	if len(list) != 1 || list[0] != want {
		t.Errorf("curated table %+v, want [%+v]", list, want)
	}
	if len(curatedFronts()) != len(list) || !(*Fronts)(nil).Curated("cloudflare-ech.com") {
		t.Error("curated set not loaded")
	}

	entry := func(name, op, src, day string) string {
		return fmt.Sprintf(`{"name":%q,"operator":%q,"source":%q,"verifiedOn":%q}`, name, op, src, day)
	}
	ok := entry("front.example", "Op", "https://example.org/doc", "2026-12-04")
	if _, err := parseCurated([]byte("[" + ok + "]")); err != nil {
		t.Fatalf("valid entry rejected: %v", err)
	}
	for _, bad := range []string{
		entry("Front.Example", "Op", "https://example.org/doc", "2026-12-04"),  // not lower case
		entry("front.example.", "Op", "https://example.org/doc", "2026-12-04"), // trailing dot
		entry("192.0.2.1", "Op", "https://example.org/doc", "2026-12-04"),
		entry("not a name", "Op", "https://example.org/doc", "2026-12-04"),
		entry("", "Op", "https://example.org/doc", "2026-12-04"),
		entry("front.example", "", "https://example.org/doc", "2026-12-04"),
		entry("front.example", "Op", "http://example.org/doc", "2026-12-04"),
		entry("front.example", "Op", "https:///doc", "2026-12-04"),
		entry("front.example", "Op", "https://user@example.org/doc", "2026-12-04"),
		entry("front.example", "Op", "example.org/doc", "2026-12-04"),
		entry("front.example", "Op", "", "2026-12-04"),
		entry("front.example", "Op", "https://example.org/doc", "04/12/2026"),
		entry("front.example", "Op", "https://example.org/doc", "2026-12-4"),
		entry("front.example", "Op", "https://example.org/doc", "2026-02-30"),
		entry("front.example", "Op", "https://example.org/doc", ""),
		`{"name":"front.example","operator":"Op","source":"https://example.org/doc"}`,
		`{"name":"front.example","operator":"Op","source":"https://example.org/doc","verifiedOn":"2026-12-04","extra":1}`,
		ok + "," + ok, // duplicate
	} {
		if _, err := parseCurated([]byte("[" + bad + "]")); err == nil {
			t.Errorf("entry accepted: %s", bad)
		}
	}
	if _, err := parseCurated([]byte("[" + ok + "] []")); err == nil {
		t.Error("trailing data accepted")
	}
}

// TestFronts: configured names in lower case, invalid ones ignored, at
// most MaxConfiguredFronts; the curated table is always known.
func TestFronts(t *testing.T) {
	f := NewFronts([]string{"Config.Example", "not a name", "", "1.2.3.4", "b.example."})
	if !f.Configured("config.example") || !f.Configured("b.example") || f.Len() != 2 {
		t.Errorf("configured: len %d", f.Len())
	}
	if !f.Curated("cloudflare-ech.com") || f.Configured("cloudflare-ech.com") || f.Curated("config.example") {
		t.Error("curated and configured mixed")
	}
	many := make([]string, MaxConfiguredFronts+10)
	for i := range many {
		many[i] = fmt.Sprintf("f%d.example", i)
	}
	if f := NewFronts(many); f.Len() != MaxConfiguredFronts {
		t.Errorf("%d configured, want %d", f.Len(), MaxConfiguredFronts)
	}
	if got := NormalizeFronts([]string{"A.example", "a.example", "x y", strings.Repeat("a", 64) + ".example", "b.example."}); strings.Join(got, ",") != "a.example,b.example" {
		t.Errorf("NormalizeFronts = %q", got)
	}
	var nilFronts *Fronts
	if nilFronts.Configured("config.example") || nilFronts.Len() != 0 {
		t.Error("nil Fronts")
	}
}
