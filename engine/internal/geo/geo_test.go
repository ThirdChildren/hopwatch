// SPDX-License-Identifier: GPL-3.0-or-later

package geo

import (
	"net/netip"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestSpecial(t *testing.T) {
	special := []string{
		// IPv4
		"0.0.0.0", "0.1.2.3", "10.0.0.1", "10.255.255.255", "100.64.0.1", "100.127.255.255",
		"127.0.0.1", "169.254.1.1", "172.16.0.1", "172.31.255.255", "192.0.0.8",
		"192.0.2.1", "192.88.99.1", "192.168.1.1", "198.18.0.1", "198.19.255.255",
		"198.51.100.7", "203.0.113.53", "224.0.0.251", "239.255.255.250", "240.0.0.1",
		"255.255.255.255",
		// IPv6
		"::", "::1", "fe80::1", "fc00::1", "fd00:6877::1", "ff02::fb", "fec0::1",
		"100::1", "2001::1", "2001:2::1", "2001:db8::1", "3fff::1", "::1.2.3.4",
		"5f00::1", "4000::1",
	}
	for _, s := range special {
		if a := Normalize(netip.MustParseAddr(s)); !Special(a) {
			t.Errorf("Special(%s) = false, want true", s)
		}
	}
	public := []string{
		"1.1.1.1", "11.1.2.3", "100.63.255.255", "100.128.0.0", "172.15.255.255",
		"172.32.0.0", "192.0.1.255", "192.169.0.0", "198.17.255.255", "198.20.0.0",
		"223.255.255.255", "2a00:1::1", "2606:4700::1", "2002:b01:203::1", "2001:200::1",
	}
	for _, s := range public {
		if a := Normalize(netip.MustParseAddr(s)); Special(a) {
			t.Errorf("Special(%s) = true, want false", s)
		}
	}
	if !Special(netip.Addr{}) {
		t.Error("Special(invalid) = false, want true")
	}
}

func TestNormalize(t *testing.T) {
	for in, want := range map[string]string{
		"::ffff:11.1.2.3":    "11.1.2.3",
		"::ffff:10.0.0.1":    "10.0.0.1",
		"64:ff9b::b01:203":   "11.1.2.3",
		"64:ff9b::a00:1":     "10.0.0.1",
		"fe80::1%wlan0":      "fe80::1",
		"2a00:1::1":          "2a00:1::1",
		"64:ff9b:1::b01:203": "64:ff9b:1::b01:203", // local-use prefix: not unwrapped
	} {
		if got := Normalize(netip.MustParseAddr(in)); got.String() != want {
			t.Errorf("Normalize(%s) = %s, want %s", in, got, want)
		}
	}
	// A NAT64 address of a private IPv4 address is special.
	if !Special(Normalize(netip.MustParseAddr("64:ff9b::a00:1"))) {
		t.Error("64:ff9b::10.0.0.1 is not special")
	}
}

func TestKind(t *testing.T) {
	for _, s := range []string{"country", "asn"} {
		k, ok := ParseKind(s)
		if !ok || k.String() != s {
			t.Errorf("ParseKind(%s) = %v, %v", s, k, ok)
		}
	}
	for _, s := range []string{"", "city", "Country", "ASN", "ixp"} {
		if _, ok := ParseKind(s); ok {
			t.Errorf("ParseKind(%q) ok, want unknown", s)
		}
	}
	if Kind(9).String() != "unknown" {
		t.Error("Kind(9).String()")
	}
}

func TestValidCC(t *testing.T) {
	for s, want := range map[string]bool{"XA": true, "XK": true, "US": true, "ZZ": false, "x1": false, "usa": false, "": false, "U": false, "U1": false} {
		if validCC(s) != want {
			t.Errorf("validCC(%q) = %v", s, !want)
		}
	}
}

func TestCleanType(t *testing.T) {
	if got := cleanType("DBIP-Country-Lite"); got != "DBIP-Country-Lite" {
		t.Errorf("cleanType(plain) = %q", got)
	}
	if got := cleanType("Country\x00\n\"é"); got != "Country??\"??" {
		t.Errorf("cleanType(control) = %q", got)
	}
	if got := cleanType(strings.Repeat("A", 300)); len(got) != maxTypeLen {
		t.Errorf("cleanType(long) = %d bytes, want %d", len(got), maxTypeLen)
	}
}

func TestCleanOrg(t *testing.T) {
	if got := cleanOrg(orgA); got != orgA {
		t.Errorf("cleanOrg(short) = %q", got)
	}
	got := cleanOrg(longOrg())
	if len(got) > maxOrgLen || len(got) < maxOrgLen-utf8.UTFMax || !utf8.ValidString(got) {
		t.Errorf("cleanOrg(long) = %d bytes, valid UTF-8 %v", len(got), utf8.ValidString(got))
	}
}
