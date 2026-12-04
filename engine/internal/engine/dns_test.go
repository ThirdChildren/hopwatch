// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"bytes"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

var fakeDNSAddr = netip.MustParseAddr("10.111.222.2")

// dnsHarness starts the engine with the fake DNS on and the network DNS
// servers 192.0.2.53 and 192.0.2.54 redirected to a and b.
func dnsHarness(t *testing.T, a, b *dnsfake.Server, servers ...string) *harness {
	t.Helper()
	cfg := batchConfig(50)
	cfg.FakeDNS = fakeDNSAddr.String()
	cfg.DNSServers = servers
	m := map[netip.Addr]netip.AddrPort{
		netip.MustParseAddr("192.0.2.53"): a.AddrPort(),
		netip.MustParseAddr("192.0.2.54"): b.AddrPort(),
	}
	return newHarnessOpts(t, cfg, &fakeController{}, nil, options{
		dnsTimeout: 200 * time.Millisecond,
		dialer: func(p upstream.ProtectFunc) upstream.Dialer {
			return netpair.RedirectDialer{Inner: upstream.NewDirect(p), Map: func(dst netip.AddrPort) netip.AddrPort {
				if to, ok := m[dst.Addr()]; ok {
					return to
				}
				return netpair.ToLoopbackPort(dst)
			}}
		},
	})
}

func startDNS(t *testing.T) *dnsfake.Server {
	t.Helper()
	s, err := dnsfake.Start(func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, netip.MustParseAddr("203.0.113.7"))}, nil)
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

func (h *harness) dnsQuery(t *testing.T, id uint16) []byte {
	t.Helper()
	c, err := h.app.DialUDP(netip.AddrPortFrom(fakeDNSAddr, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write(dnsfake.Query(id, "www.example.org.", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 4096)
	n, err := c.Read(buf)
	if err != nil {
		t.Fatalf("no answer to query %d: %v", id, err)
	}
	return buf[:n]
}

// TestUpdateConfigDNSServers: UpdateConfig switches the servers of the
// fake DNS without a restart; the counters reach Stats; fake DNS queries
// are never flows.
func TestUpdateConfigDNSServers(t *testing.T) {
	a, b := startDNS(t), startDNS(t)
	h := dnsHarness(t, a, b, "192.0.2.53")
	if r := h.dnsQuery(t, 1); len(r) < 12 || r[3]&0x0f != 0 {
		t.Fatalf("answer %x", r)
	}
	if err := h.eng.UpdateConfig(`{"dnsServers":["192.0.2.54"]}`); err != nil {
		t.Fatal(err)
	}
	h.eng.NetworkChanged()
	h.dnsQuery(t, 2)
	if len(a.Queries()) != 1 || len(b.Queries()) != 1 {
		t.Errorf("queries a/b = %d/%d, want 1/1", len(a.Queries()), len(b.Queries()))
	}
	if err := h.eng.UpdateConfig(`{"dnsServers":[]}`); err != nil {
		t.Fatal(err)
	}
	if r := h.dnsQuery(t, 3); r[3]&0x0f != 2 || !bytes.Equal(r[:2], []byte{0, 3}) {
		t.Errorf("no servers: %x, want SERVFAIL with id 3", r)
	}
	s := h.eng.Stats()
	if s.DNSQueries != 3 || s.DNSFailures != 1 || s.UDPOpened != 0 || s.FlowsOpened != 0 {
		t.Errorf("stats %+v", s)
	}
	if !strings.Contains(s.JSON(), `"dnsQueries":3`) {
		t.Errorf("JSON %s", s.JSON())
	}
	stop(t, h.eng)
	if n := len(ofType(h.sink.snapshot(), "flow_open")); n != 0 {
		t.Errorf("%d flow_open for fake DNS queries", n)
	}
}

// TestFakeDNSOff: without fakeDns, traffic to that address is an ordinary
// flow (M0 behaviour).
func TestFakeDNSOff(t *testing.T) {
	_, us := echoServers(t)
	h := newHarness(t, batchConfig(50), &fakeController{})
	c, err := h.app.DialUDP(netip.AddrPortFrom(fakeDNSAddr, us.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	roundTrip(t, c, "not dns")
	if s := h.eng.Stats(); s.UDPOpened != 1 || s.DNSQueries != 0 || s.DNSRejected != 0 {
		t.Errorf("stats %+v", s)
	}
}
