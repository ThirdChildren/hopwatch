// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"net/netip"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
)

// flowGeo adapts the GeoIP registry to the flow tracker: the geo of
// flow_open (ADR-043). A flow gets no geo when no database is loaded and
// its destination is public; a private or special destination always gets
// acc "none" without a lookup.
func flowGeo(reg *geo.Registry) func(netip.Addr) *flow.Geo {
	return func(a netip.Addr) *flow.Geo {
		info, ok := reg.Lookup(a)
		if !ok {
			return nil
		}
		return &flow.Geo{CC: info.CC, ASN: info.ASN, Org: info.Org, Acc: info.Acc}
	}
}

// geoLoaded reports the loaded databases for Stats.geo.
func geoLoaded(reg *geo.Registry) GeoLoaded {
	if reg == nil {
		return GeoLoaded{}
	}
	country, asn := reg.Loaded()
	return GeoLoaded{Country: country, ASN: asn}
}
