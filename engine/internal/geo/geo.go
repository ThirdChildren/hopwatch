// SPDX-License-Identifier: GPL-3.0-or-later

// Package geo looks up the country and the autonomous system of an IP
// address in MaxMind DB files (DB-IP Lite in the APK, ADR-043).
//
// The databases live in a process-wide Registry, independent of the engine
// runs: the app loads them once with mobile.LoadGeoDB and the engine looks
// them up when a flow opens. The files are memory-mapped from a path given
// by the app; this package never touches the network.
//
// Private and special-purpose addresses (RFC 1918, CGNAT, loopback,
// link-local, ULA, multicast, documentation...) are never looked up: their
// location is meaningless, and the answer is Acc "none" (see Special).
package geo

import (
	"net/netip"
	"unicode/utf8"
)

// Kind names a database of the registry.
type Kind uint8

// Database kinds. City (M2) and IXP (M3) will follow.
const (
	KindCountry Kind = iota
	KindASN
	numKinds
)

// String returns the name used by mobile.LoadGeoDB ("country", "asn").
func (k Kind) String() string {
	switch k {
	case KindCountry:
		return "country"
	case KindASN:
		return "asn"
	default:
		return "unknown"
	}
}

// ParseKind parses the kind argument of mobile.LoadGeoDB.
func ParseKind(s string) (Kind, bool) {
	switch s {
	case "country":
		return KindCountry, true
	case "asn":
		return KindASN, true
	default:
		return 0, false
	}
}

// typeMarker is the substring the database_type metadata of a database
// of each kind must contain ("DBIP-Country-Lite", "GeoLite2-Country",
// "DBIP-ASN-Lite (compat=GeoLite2-ASN)", "GeoLite2-ASN").
func (k Kind) typeMarker() string {
	if k == KindASN {
		return "ASN"
	}
	return "Country"
}

// Accuracy of a location (geo.acc in flow_open).
const (
	// AccCountry: the country is known.
	AccCountry = "country"
	// AccNone: no location, either because the address is private or
	// special, or because the loaded databases do not know it.
	AccNone = "none"
)

// Info is the result of a lookup. Empty fields are unknown.
type Info struct {
	CC  string // ISO 3166-1 alpha-2, upper case
	ASN uint32
	Org string
	Acc string // AccCountry or AccNone
}

// maxOrgLen bounds the organisation name copied from a database record.
const maxOrgLen = 256

// countryRecord and asnRecord are the parts of the records we read; the
// decoder skips every other key (names in many languages, continent...).
type countryRecord struct {
	Country struct {
		ISOCode string `maxminddb:"iso_code"`
	} `maxminddb:"country"`
}

type asnRecord struct {
	Number uint32 `maxminddb:"autonomous_system_number"`
	Org    string `maxminddb:"autonomous_system_organization"`
}

// validCC reports whether s is a usable country code: two ASCII upper-case
// letters, except "ZZ", which DB-IP uses for "Undefined" (user-assigned
// codes such as XK, Kosovo, stay valid).
func validCC(s string) bool {
	return len(s) == 2 && s[0] >= 'A' && s[0] <= 'Z' && s[1] >= 'A' && s[1] <= 'Z' && s != "ZZ"
}

// maxTypeLen bounds the database_type copied into the metadata and the
// errors returned to the app.
const maxTypeLen = 128

// cleanType returns the database_type cut to maxTypeLen bytes, with every
// byte outside printable ASCII replaced by '?'.
func cleanType(s string) string {
	if len(s) > maxTypeLen {
		s = s[:maxTypeLen]
	}
	b := []byte(s)
	for i, c := range b {
		if c < 0x20 || c > 0x7e {
			b[i] = '?'
		}
	}
	return string(b)
}

// cleanOrg trims an organisation name to maxOrgLen bytes on a rune
// boundary. Invalid UTF-8 is left to the JSON encoders, which replace it.
func cleanOrg(s string) string {
	if len(s) <= maxOrgLen {
		return s
	}
	cut := maxOrgLen
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}

// nat64 is the well-known NAT64 prefix (RFC 6052): on IPv6-only networks
// with NAT64/DNS64 (common on mobile networks) every IPv4 destination
// appears as 64:ff9b::a.b.c.d. The location is that of the embedded IPv4
// address. Network-specific NAT64 prefixes are not recognised.
var nat64 = netip.MustParsePrefix("64:ff9b::/96")

// specialV4 and specialV6 are the ranges that are never looked up
// (IANA special-purpose address registries, RFC 6890 and updates). IPv6
// addresses outside 2000::/3 (global unicast) are special too.
//
// The whole of 2001::/23 is excluded: in MaxMind-format databases Teredo
// (2001::/32) is an alias of the IPv4 address of the Teredo server, not of
// the peer, so its answer would be wrong; the few globally reachable
// sub-blocks are anycast services (AS112, PCP...) that DB-IP Lite does not
// locate anyway. 2002::/16 (6to4) is looked up: there the alias points to
// the IPv4 address of the 6to4 gateway, which is where the traffic goes.
var (
	specialV4 = prefixes(
		"0.0.0.0/8",       // "this network"
		"10.0.0.0/8",      // RFC 1918
		"100.64.0.0/10",   // shared address space, CGNAT (RFC 6598)
		"127.0.0.0/8",     // loopback
		"169.254.0.0/16",  // link-local
		"172.16.0.0/12",   // RFC 1918
		"192.0.0.0/24",    // IETF protocol assignments
		"192.0.2.0/24",    // documentation (TEST-NET-1)
		"192.88.99.0/24",  // 6to4 relay anycast (deprecated)
		"192.168.0.0/16",  // RFC 1918
		"198.18.0.0/15",   // benchmarking
		"198.51.100.0/24", // documentation (TEST-NET-2)
		"203.0.113.0/24",  // documentation (TEST-NET-3)
		"224.0.0.0/3",     // multicast, reserved, limited broadcast
	)
	globalV6  = netip.MustParsePrefix("2000::/3")
	specialV6 = prefixes(
		"2001::/23",     // IETF protocol assignments (Teredo, ORCHID, benchmarking...)
		"2001:db8::/32", // documentation
		"3fff::/20",     // documentation (RFC 9637)
	)
)

func prefixes(ss ...string) []netip.Prefix {
	out := make([]netip.Prefix, len(ss))
	for i, s := range ss {
		out[i] = netip.MustParsePrefix(s)
	}
	return out
}

// Normalize returns the address to look up for a: without zone, IPv4
// unmapped from IPv4-mapped IPv6, and the embedded IPv4 address of the
// well-known NAT64 prefix.
func Normalize(a netip.Addr) netip.Addr {
	a = a.WithZone("").Unmap()
	if a.Is6() && nat64.Contains(a) {
		b := a.As16()
		return netip.AddrFrom4([4]byte(b[12:]))
	}
	return a
}

// Special reports whether a normalized address (see Normalize) is private
// or special-purpose, so that it is never looked up: RFC 1918, CGNAT
// 100.64.0.0/10, loopback, link-local, ULA, multicast, documentation,
// benchmarking, reserved and every IPv6 address outside 2000::/3. An
// invalid address is special.
func Special(a netip.Addr) bool {
	switch {
	case !a.IsValid():
		return true
	case a.Is4():
		return inAny(specialV4, a)
	default:
		return !globalV6.Contains(a) || inAny(specialV6, a)
	}
}

func inAny(ps []netip.Prefix, a netip.Addr) bool {
	for _, p := range ps {
		if p.Contains(a) {
			return true
		}
	}
	return false
}
