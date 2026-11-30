// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"io"
	"net/netip"
	"testing"

	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/mmdbfix"
)

// TestFlowOpenGeo: flow_open carries the geo of the destination from the
// registry (a public destination is looked up, a documentation address is
// not), failed dials included, and Stats.geo reports the databases. The
// registry is replaced while the engine runs.
func TestFlowOpenGeo(t *testing.T) {
	reg := geo.NewRegistry(nil)
	defer reg.Close()
	ts, us := echoServers(t)
	h := newHarnessGeo(t, batchConfig(50), &fakeController{}, nil, reg)
	defer h.cleanup()

	if s := h.eng.Stats(); s.Geo != (GeoLoaded{}) {
		t.Errorf("Stats.geo with no database = %+v", s.Geo)
	}
	// Public destination, no database loaded: no geo at all.
	public := netip.MustParseAddr("11.1.2.3")
	tcpRoundTrip(t, h, public, ts.Port())

	if _, err := reg.Load("country", mmdbfix.Write(t, "DBIP-Country-Lite", 6,
		mmdbfix.Entry{CIDR: "11.0.0.0/8", Data: mmdbfix.Country("XA")},
		mmdbfix.Entry{CIDR: "198.51.100.0/24", Data: mmdbfix.Country("XP")})); err != nil {
		t.Fatal(err)
	}
	if _, err := reg.Load("asn", mmdbfix.Write(t, "DBIP-ASN-Lite (compat=GeoLite2-ASN)", 6,
		mmdbfix.Entry{CIDR: "11.0.0.0/8", Data: mmdbfix.ASN(4200000001, "Synthetic Org A")})); err != nil {
		t.Fatal(err)
	}
	if s := h.eng.Stats(); s.Geo != (GeoLoaded{Country: true, ASN: true}) {
		t.Errorf("Stats.geo = %+v, want both", s.Geo)
	}
	tcpRoundTrip(t, h, public, ts.Port())
	// Documentation address (remote), mapped in the fixture: no lookup.
	tcpRoundTrip(t, h, remote, ts.Port())
	// UDP to the public destination.
	u, err := h.app.DialUDP(netip.AddrPortFrom(public, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	roundTrip(t, u, "dgram")
	_ = u.Close()
	// A failed dial (nothing listens on the port) has geo too.
	if c, err := h.app.DialTCP(t.Context(), netip.AddrPortFrom(public, closedPort(t))); err == nil {
		_ = c.Close()
		t.Fatal("dial to a closed port succeeded")
	}

	waitUntil(t, "5 flow_open", func() bool { return len(ofType(h.sink.snapshot(), "flow_open")) == 5 })
	opens := ofType(h.sink.snapshot(), "flow_open")
	full := map[string]any{"cc": "XA", "asn": 4200000001.0, "org": "Synthetic Org A", "acc": "country"}
	for i, want := range []map[string]any{nil, full, {"acc": "none"}, full, full} {
		got, _ := opens[i]["geo"].(map[string]any)
		if !sameGeo(got, want) {
			t.Errorf("flow_open %d (%v) geo = %v, want %v", i, opens[i]["dst"], opens[i]["geo"], want)
		}
	}
	if opens[4]["proto"] != 6.0 {
		t.Errorf("last flow_open = %v, want the failed TCP dial", opens[4])
	}
}

func tcpRoundTrip(t *testing.T, h *harness, dst netip.Addr, port uint16) {
	t.Helper()
	c, err := h.app.DialTCP(t.Context(), netip.AddrPortFrom(dst, port))
	if err != nil {
		t.Fatal(err)
	}
	roundTrip(t, c, "geo")
	_ = c.CloseWrite()
	_, _ = io.Copy(io.Discard, c)
	_ = c.Close()
}

func sameGeo(got, want map[string]any) bool {
	if len(got) != len(want) {
		return false
	}
	for k, v := range want {
		if got[k] != v {
			return false
		}
	}
	return true
}
