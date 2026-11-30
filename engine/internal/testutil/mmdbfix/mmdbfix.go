// SPDX-License-Identifier: GPL-3.0-or-later

// Package mmdbfix writes synthetic MaxMind DB files for the tests of the
// GeoIP code (github.com/maxmind/mmdbwriter, a test-only dependency). No
// real GeoIP data goes into the tests: use user-assigned country codes
// (XA...XZ), private-use AS numbers (RFC 6996) and invented organisations.
package mmdbfix

import (
	"net"
	"os"
	"testing"

	"github.com/maxmind/mmdbwriter"
	"github.com/maxmind/mmdbwriter/mmdbtype"
)

// Entry is a network (CIDR) and its record.
type Entry struct {
	CIDR string
	Data mmdbtype.Map
}

// Country is a record of a country database (GeoLite2/DB-IP layout).
func Country(cc string) mmdbtype.Map {
	return mmdbtype.Map{
		"country": mmdbtype.Map{
			"iso_code": mmdbtype.String(cc),
			"names":    mmdbtype.Map{"en": mmdbtype.String("Synthetic " + cc)},
		},
		"continent": mmdbtype.Map{"code": mmdbtype.String("XX")},
	}
}

// ASN is a record of an ASN database.
func ASN(n uint32, org string) mmdbtype.Map {
	return mmdbtype.Map{
		"autonomous_system_number":       mmdbtype.Uint32(n),
		"autonomous_system_organization": mmdbtype.String(org),
	}
}

// BuildEpoch is the build_epoch of every fixture.
const BuildEpoch = 1764547200

// Write writes a database of type dbType (database_type) and IP version
// ipVersion (4 or 6; IPv6 entries are skipped in an IPv4 database) to a
// temporary file of t and returns its path. Reserved networks may be
// mapped, so that tests can prove they are never looked up.
func Write(t testing.TB, dbType string, ipVersion int, entries ...Entry) string {
	t.Helper()
	tree, err := mmdbwriter.New(mmdbwriter.Options{
		DatabaseType:            dbType,
		IPVersion:               ipVersion,
		RecordSize:              24,
		BuildEpoch:              BuildEpoch,
		IncludeReservedNetworks: true,
	})
	if err != nil {
		t.Fatalf("mmdbwriter.New: %v", err)
	}
	for _, e := range entries {
		_, network, err := net.ParseCIDR(e.CIDR)
		if err != nil {
			t.Fatalf("ParseCIDR(%s): %v", e.CIDR, err)
		}
		if ipVersion == 4 && network.IP.To4() == nil {
			continue
		}
		if err := tree.Insert(network, e.Data); err != nil {
			t.Fatalf("Insert(%s): %v", e.CIDR, err)
		}
	}
	f, err := os.CreateTemp(t.TempDir(), "*.mmdb")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tree.WriteTo(f); err != nil {
		_ = f.Close()
		t.Fatalf("WriteTo: %v", err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	return f.Name()
}
