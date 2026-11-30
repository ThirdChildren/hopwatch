// SPDX-License-Identifier: GPL-3.0-or-later

package geo

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/mmdbfix"
)

// Synthetic fixtures only (see mmdbfix): no real GeoIP data in the tests.
const (
	asnA = 4200000001
	asnB = 4200000002
	orgA = "Synthetic Org A"
	orgB = "Synthetic Org B"
)

// Addresses used by the tests. 11.0.0.0/8 and 2a00:1::/32 are ordinary
// public ranges: the fixtures map them to invented data.
const (
	pubV4      = "11.1.2.3"
	pubV6      = "2a00:1::1"
	badCCV4    = "12.0.0.1"          // record with an invalid country code
	longOrgV4  = "13.0.0.1"          // record with an over-long organisation
	unknownV4  = "14.0.0.1"          // in no record
	zzV4       = "15.0.0.1"          // record with ZZ, DB-IP's "Undefined"
	sixToFour  = "2002:b01:203::1"   // 6to4: alias of 11.1.2.3 in the fixtures
	teredo     = "2001:0:b01:203::1" // Teredo: alias of the server 11.1.2.3, never looked up
	privateV4  = "10.1.2.3"          // in a record of the fixture, never looked up
	privateV6  = "fd00::1"           // idem
	nat64ToPub = "64:ff9b::b01:203"
)

func countryEntries(cc string) []mmdbfix.Entry {
	return []mmdbfix.Entry{
		{CIDR: "11.0.0.0/8", Data: mmdbfix.Country(cc)},
		{CIDR: "2a00:1::/32", Data: mmdbfix.Country("XB")},
		{CIDR: "12.0.0.0/8", Data: mmdbfix.Country("x1")},
		{CIDR: "15.0.0.0/8", Data: mmdbfix.Country("ZZ")},
		{CIDR: "10.0.0.0/8", Data: mmdbfix.Country("XP")},
		{CIDR: "fd00::/8", Data: mmdbfix.Country("XP")},
	}
}

func longOrg() string {
	b := make([]byte, 0, 400)
	for len(b) < 300 {
		b = append(b, "Orgé "...) // 6 bytes, 2 of them a multi-byte rune
	}
	return string(b)
}

func asnEntries() []mmdbfix.Entry {
	return []mmdbfix.Entry{
		{CIDR: "11.0.0.0/8", Data: mmdbfix.ASN(asnA, orgA)},
		{CIDR: "2a00:1::/32", Data: mmdbfix.ASN(asnB, orgB)},
		{CIDR: "13.0.0.0/8", Data: mmdbfix.ASN(asnA, longOrg())},
		{CIDR: "10.0.0.0/8", Data: mmdbfix.ASN(asnB, orgB)},
	}
}

// writeDB writes a synthetic MaxMind DB and returns its path.
func writeDB(t testing.TB, dbType string, ipVersion int, entries []mmdbfix.Entry) string {
	t.Helper()
	return mmdbfix.Write(t, dbType, ipVersion, entries...)
}

func countryDB(t testing.TB) string {
	return writeDB(t, "DBIP-Country-Lite", 6, countryEntries("XA"))
}

func asnDB(t testing.TB) string {
	return writeDB(t, "DBIP-ASN-Lite (compat=GeoLite2-ASN)", 6, asnEntries())
}

// loaded returns a registry with both fixtures loaded.
func loaded(t testing.TB) *Registry {
	t.Helper()
	r := NewRegistry(nil)
	t.Cleanup(r.Close)
	if _, err := r.Load("country", countryDB(t)); err != nil {
		t.Fatalf("Load country: %v", err)
	}
	if _, err := r.Load("asn", asnDB(t)); err != nil {
		t.Fatalf("Load asn: %v", err)
	}
	return r
}

func garbageFile(t testing.TB) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "garbage.mmdb")
	if err := os.WriteFile(p, []byte("not a maxmind db"), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}
