// SPDX-License-Identifier: GPL-3.0-or-later

package geo

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/oschwald/maxminddb-golang/v2"
	"go.uber.org/goleak"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

func addr(s string) netip.Addr { return netip.MustParseAddr(s) }

func TestLoadMetadata(t *testing.T) {
	r := NewRegistry(nil)
	defer r.Close()
	m, err := r.Load("country", countryDB(t))
	if err != nil {
		t.Fatal(err)
	}
	want := `{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}`
	if got := m.JSON(); got != want {
		t.Errorf("metadata = %s, want %s", got, want)
	}
	m, err = r.Load("asn", writeDB(t, "GeoLite2-ASN", 4, asnEntries()))
	if err != nil {
		t.Fatal(err)
	}
	if m.Kind != "asn" || m.Type != "GeoLite2-ASN" || m.IPVersion != 4 {
		t.Errorf("asn metadata = %+v", m)
	}
	if c, a := r.Loaded(); !c || !a {
		t.Errorf("Loaded = %v, %v", c, a)
	}
	m, err = r.Load("country", "")
	if err != nil || m.JSON() != `{"kind":"country"}` {
		t.Errorf("unload = %s, %v", m.JSON(), err)
	}
	if c, a := r.Loaded(); c || !a {
		t.Errorf("Loaded after unload = %v, %v", c, a)
	}
}

func TestLoadErrors(t *testing.T) {
	r := loaded(t)
	before := r.dbs[KindCountry].Load()
	cases := []struct {
		name, kind, path string
	}{
		{"unknown kind", "city", countryDB(t)},
		{"missing file", "country", filepath.Join(t.TempDir(), "missing.mmdb")},
		{"empty file", "country", func() string {
			p := filepath.Join(t.TempDir(), "empty.mmdb")
			_ = os.WriteFile(p, nil, 0o600)
			return p
		}()},
		{"garbage", "country", garbageFile(t)},
		{"asn file as country", "country", asnDB(t)},
		{"country file as asn", "asn", countryDB(t)},
		{"city type as country", "country", writeDB(t, "DBIP-City-Lite", 6, countryEntries("XA"))},
		{"directory", "country", t.TempDir()},
	}
	for _, c := range cases {
		if m, err := r.Load(c.kind, c.path); err == nil {
			t.Errorf("%s: Load = %+v, want an error", c.name, m)
		}
	}
	if _, err := r.Load("city", ""); !errors.Is(err, ErrUnknownKind) {
		t.Errorf("unknown kind with empty path = %v", err)
	}
	// The databases loaded before stay installed and usable.
	if r.dbs[KindCountry].Load() != before {
		t.Error("a failed Load replaced the country database")
	}
	if info, _ := r.Lookup(addr(pubV4)); info.CC != "XA" || info.ASN != asnA {
		t.Errorf("lookup after failed loads = %+v", info)
	}
}

// TestLoadFaultIsAnError: a fault on the new mapping while loading (the
// file truncated during Load) becomes an error, not a crash, and the
// previous database stays installed. The hook truncates the file between
// the mapping and a read of it, which faults deterministically.
func TestLoadFaultIsAnError(t *testing.T) {
	r := loaded(t)
	before := r.dbs[KindCountry].Load()
	defer func(f func(string) (*maxminddb.Reader, error)) { openReader = f }(openReader)
	openReader = func(p string) (*maxminddb.Reader, error) {
		rd, err := maxminddb.Open(p)
		if err != nil {
			return nil, err
		}
		if err := os.Truncate(p, 0); err != nil {
			t.Error(err)
		}
		rd.Lookup(addr(pubV4)) // reads the truncated mapping: SIGBUS
		return rd, nil
	}
	_, err := r.Load("country", countryDB(t))
	if err == nil || !strings.Contains(err.Error(), "unreadable") {
		t.Fatalf("Load of a file truncated while loading = %v, want an error", err)
	}
	if r.dbs[KindCountry].Load() != before {
		t.Error("the failed Load replaced the country database")
	}
}

// TestLoadCleansType: database_type reaches the metadata and the errors
// as at most 128 printable ASCII bytes.
func TestLoadCleansType(t *testing.T) {
	r := NewRegistry(nil)
	defer r.Close()
	m, err := r.Load("country", writeDB(t, "X-Country\x01\n"+strings.Repeat("y", 200), 6, countryEntries("XA")))
	if err != nil {
		t.Fatal(err)
	}
	if len(m.Type) != maxTypeLen || !strings.HasPrefix(m.Type, "X-Country??yyy") {
		t.Errorf("Type = %q (%d bytes)", m.Type, len(m.Type))
	}
	_, err = r.Load("asn", writeDB(t, "Bad\x00"+strings.Repeat("z", 200), 6, asnEntries()))
	if err == nil || strings.ContainsRune(err.Error(), 0) || strings.Contains(err.Error(), strings.Repeat("z", maxTypeLen)) {
		t.Errorf("Load error = %q", err)
	}
}

func TestLookup(t *testing.T) {
	r := loaded(t)
	cases := []struct {
		ip   string
		want Info
	}{
		{pubV4, Info{CC: "XA", ASN: asnA, Org: orgA, Acc: AccCountry}},
		{pubV6, Info{CC: "XB", ASN: asnB, Org: orgB, Acc: AccCountry}},
		{"::ffff:" + pubV4, Info{CC: "XA", ASN: asnA, Org: orgA, Acc: AccCountry}},
		{nat64ToPub, Info{CC: "XA", ASN: asnA, Org: orgA, Acc: AccCountry}},
		{badCCV4, Info{Acc: AccNone}},
		{zzV4, Info{Acc: AccNone}},
		{sixToFour, Info{CC: "XA", ASN: asnA, Org: orgA, Acc: AccCountry}},
		{teredo, Info{Acc: AccNone}},
		{unknownV4, Info{Acc: AccNone}},
		{"2a00:2::1", Info{Acc: AccNone}},
		// In the fixtures, but private: never looked up.
		{privateV4, Info{Acc: AccNone}},
		{privateV6, Info{Acc: AccNone}},
		{"64:ff9b::a01:203", Info{Acc: AccNone}},
		{"100.64.1.1", Info{Acc: AccNone}},
	}
	for _, c := range cases {
		got, ok := r.Lookup(addr(c.ip))
		if !ok || got != c.want {
			t.Errorf("Lookup(%s) = %+v, %v; want %+v", c.ip, got, ok, c.want)
		}
	}
	got, _ := r.Lookup(addr(longOrgV4))
	if got.ASN != asnA || len(got.Org) > maxOrgLen || got.Org == "" || got.Acc != AccNone {
		t.Errorf("Lookup(long org) = ASN %d, org %d bytes, acc %s", got.ASN, len(got.Org), got.Acc)
	}
}

func TestLookupWithoutDatabases(t *testing.T) {
	r := NewRegistry(nil)
	if info, ok := r.Lookup(addr(pubV4)); ok || info != (Info{}) {
		t.Errorf("Lookup(public) without db = %+v, %v; want nothing", info, ok)
	}
	// Private addresses get acc none even without databases.
	if info, ok := r.Lookup(addr(privateV4)); !ok || info != (Info{Acc: AccNone}) {
		t.Errorf("Lookup(private) without db = %+v, %v", info, ok)
	}
	// Only the ASN database: no country, acc none.
	if _, err := r.Load("asn", asnDB(t)); err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if info, ok := r.Lookup(addr(pubV4)); !ok || info != (Info{ASN: asnA, Org: orgA, Acc: AccNone}) {
		t.Errorf("Lookup with asn only = %+v, %v", info, ok)
	}
}

func TestLookupIPv4OnlyDatabase(t *testing.T) {
	r := NewRegistry(nil)
	defer r.Close()
	if _, err := r.Load("country", writeDB(t, "DBIP-Country-Lite", 4, countryEntries("XA"))); err != nil {
		t.Fatal(err)
	}
	if info, _ := r.Lookup(addr(pubV4)); info.CC != "XA" {
		t.Errorf("v4 lookup = %+v", info)
	}
	// An IPv6 address in an IPv4-only database is an error of the reader:
	// no data, no panic.
	if info, ok := r.Lookup(addr(pubV6)); !ok || info != (Info{Acc: AccNone}) {
		t.Errorf("v6 lookup in v4 db = %+v, %v", info, ok)
	}
}

// TestReplaceClosesOldReader checks the reference counting: a replaced
// database stays mapped while a lookup holds it and is closed by the last
// release.
func TestReplaceClosesOldReader(t *testing.T) {
	r := loaded(t)
	old := r.dbs[KindCountry].Load()
	h := r.open() // a lookup in flight
	if _, err := r.Load("country", writeDB(t, "DBIP-Country-Lite", 6, countryEntries("XC"))); err != nil {
		t.Fatal(err)
	}
	if n := old.refs.Load(); n != 1 {
		t.Fatalf("old refs = %d, want 1 (the lookup in flight)", n)
	}
	// The old reader still works for the lookup in flight...
	if info, _ := h.lookup(addr(pubV4)); info.CC != "XA" {
		t.Errorf("in-flight lookup on the old db = %+v", info)
	}
	// ...new lookups see the new database...
	if info, _ := r.Lookup(addr(pubV4)); info.CC != "XC" {
		t.Errorf("lookup after replace = %+v", info)
	}
	h.close()
	// ...and the last release closes the old reader.
	if n := old.refs.Load(); n != 0 {
		t.Fatalf("old refs = %d, want 0", n)
	}
	if err := old.r.Lookup(addr(pubV4)).Err(); err == nil {
		t.Error("old reader still open after the last release")
	}
	if old.acquire() {
		t.Error("acquired a closed database")
	}
}

// TestHotSwapUnderLoad replaces the databases while lookups run on many
// goroutines (run with -race): every lookup sees a complete database,
// either version, and every replaced reader ends up closed.
func TestHotSwapUnderLoad(t *testing.T) {
	r := loaded(t)
	paths := map[string]string{
		"XA": writeDB(t, "DBIP-Country-Lite", 6, countryEntries("XA")),
		"XC": writeDB(t, "DBIP-Country-Lite", 6, countryEntries("XC")),
	}
	asnPath := asnDB(t)
	var (
		stop    atomic.Bool
		lookups atomic.Int64
		wg      sync.WaitGroup
		errs    = make(chan string, 16)
	)
	for range 8 {
		wg.Go(func() {
			for !stop.Load() {
				info, ok := r.Lookup(addr(pubV4))
				if !ok || (info.CC != "XA" && info.CC != "XC") || info.ASN != asnA {
					select {
					case errs <- fmt.Sprintf("%+v %v", info, ok):
					default:
					}
				}
				if out := r.LookupJSON(`["` + pubV4 + `","` + privateV4 + `"]`); !strings.Contains(out, `"asn":4200000001`) {
					select {
					case errs <- out:
					default:
					}
				}
				lookups.Add(1)
			}
		})
	}
	var replaced []*db
	deadline := time.Now().Add(300 * time.Millisecond)
	for i := 0; time.Now().Before(deadline) || i < 50; i++ {
		replaced = append(replaced, r.dbs[KindCountry].Load(), r.dbs[KindASN].Load())
		cc := "XA"
		if i%2 == 0 {
			cc = "XC"
		}
		if _, err := r.Load("country", paths[cc]); err != nil {
			t.Fatal(err)
		}
		if _, err := r.Load("asn", asnPath); err != nil {
			t.Fatal(err)
		}
	}
	stop.Store(true)
	wg.Wait()
	close(errs)
	for e := range errs {
		t.Errorf("bad lookup during swaps: %s", e)
	}
	if lookups.Load() == 0 {
		t.Fatal("no lookup ran")
	}
	for i, d := range replaced {
		if n := d.refs.Load(); n != 0 {
			t.Errorf("replaced db %d: refs = %d, want 0 (closed)", i, n)
		}
	}
	t.Logf("%d lookups during %d swaps", lookups.Load(), len(replaced))
}

// TestTruncatedFileDisablesDatabase truncates a loaded file in place (what
// the app must never do): the fault on the mapping disables the database
// instead of crashing the process, and is logged without the address.
func TestTruncatedFileDisablesDatabase(t *testing.T) {
	var logs bytes.Buffer
	r := NewRegistry(slog.New(slog.NewTextHandler(&logs, nil)))
	defer r.Close()
	path := countryDB(t)
	if _, err := r.Load("country", path); err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(path, 0); err != nil {
		t.Fatal(err)
	}
	info, ok := r.Lookup(addr(pubV4))
	if info.CC != "" {
		t.Errorf("lookup on a truncated file = %+v, %v", info, ok)
	}
	if c, _ := r.Loaded(); c {
		t.Error("truncated country database still reported as loaded")
	}
	if !strings.Contains(logs.String(), "database unusable") || strings.Contains(logs.String(), pubV4) {
		t.Errorf("log = %q", logs.String())
	}
	// Later lookups skip it; a new Load replaces it.
	if info, ok := r.Lookup(addr(pubV4)); ok || info != (Info{}) {
		t.Errorf("lookup after the fault = %+v, %v", info, ok)
	}
	if _, err := r.Load("country", countryDB(t)); err != nil {
		t.Fatal(err)
	}
	if info, _ := r.Lookup(addr(pubV4)); info.CC != "XA" {
		t.Errorf("lookup after reload = %+v", info)
	}
}

func TestLookupJSON(t *testing.T) {
	r := loaded(t)
	in := `["` + pubV4 + `", "` + privateV4 + `", "not an ip", "", "` + unknownV4 + `", "2A00:1::1", "fe80::1%wlan0"]`
	want := `[{"ip":"11.1.2.3","cc":"XA","asn":4200000001,"org":"Synthetic Org A","acc":"country"},` +
		`{"ip":"10.1.2.3","acc":"none"},` +
		`{"ip":"14.0.0.1","acc":"none"},` +
		`{"ip":"2A00:1::1","cc":"XB","asn":4200000002,"org":"Synthetic Org B","acc":"country"},` +
		`{"ip":"fe80::1%wlan0","acc":"none"}]`
	if got := r.LookupJSON(in); got != want {
		t.Errorf("LookupJSON =\n%s\nwant\n%s", got, want)
	}
	// No database: public addresses have "ip" only, private ones acc none.
	empty := NewRegistry(nil)
	if got := empty.LookupJSON(`["` + pubV4 + `","` + privateV4 + `"]`); got != `[{"ip":"11.1.2.3"},{"ip":"10.1.2.3","acc":"none"}]` {
		t.Errorf("LookupJSON without db = %s", got)
	}
}

func TestLookupJSONMalformed(t *testing.T) {
	r := loaded(t)
	many := func(n int) string {
		ips := make([]string, n)
		for i := range ips {
			ips[i] = pubV4
		}
		b, _ := json.Marshal(ips)
		return string(b)
	}
	for name, in := range map[string]string{
		"empty":         "",
		"null":          "null",
		"object":        `{"ip":"11.1.2.3"}`,
		"numbers":       `[1, 2]`,
		"mixed":         `["11.1.2.3", 1]`,
		"nested":        `[["11.1.2.3"]]`,
		"truncated":     `["11.1.2.3"`,
		"trailing junk": `["11.1.2.3"] x`,
		"too many":      many(MaxLookupBatch + 1),
		"too large":     `["` + strings.Repeat(" ", maxLookupInput) + `"]`,
		"empty array":   `[]`,
	} {
		if got := r.LookupJSON(in); got != "[]" {
			t.Errorf("%s: LookupJSON = %.80s, want []", name, got)
		}
	}
	// Exactly the maximum is accepted.
	var out []lookupResult
	if err := json.Unmarshal([]byte(r.LookupJSON(many(MaxLookupBatch))), &out); err != nil || len(out) != MaxLookupBatch {
		t.Errorf("LookupJSON(4096) = %d results, %v", len(out), err)
	}
}

func FuzzLookupJSON(f *testing.F) {
	for _, s := range []string{`["11.1.2.3","10.1.2.3"]`, `[]`, `["::ffff:11.1.2.3","64:ff9b::b01:203"]`, `["fe80::1%\u0000"]`, `[null]`} {
		f.Add(s)
	}
	r := loaded(f)
	f.Fuzz(func(t *testing.T, in string) {
		out := r.LookupJSON(in)
		var v []map[string]any
		if err := json.Unmarshal([]byte(out), &v); err != nil {
			t.Fatalf("LookupJSON(%q) = %q: invalid JSON: %v", in, out, err)
		}
	})
}

func BenchmarkLookup(b *testing.B) {
	r := loaded(b)
	for _, ip := range []string{pubV4, pubV6, unknownV4, privateV4} {
		a := addr(ip)
		b.Run(ip, func(b *testing.B) {
			b.ReportAllocs()
			for b.Loop() {
				r.Lookup(a)
			}
		})
	}
}

func BenchmarkLookupParallel(b *testing.B) {
	r := loaded(b)
	a := addr(pubV4)
	b.ReportAllocs()
	b.RunParallel(func(pb *testing.PB) {
		for pb.Next() {
			r.Lookup(a)
		}
	})
}
