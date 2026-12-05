// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dotfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// Addresses of the DoT resolvers in the engine tests (redirected to
// loopback servers) and their TLS name.
var (
	dotAddrA = netip.MustParseAddr("192.0.2.1")
	dotAddrB = netip.MustParseAddr("192.0.2.2")
)

const dotTestName = "dns.test"

// dotWorld is a test CA, DoT servers and a network DNS server (at
// 192.0.2.53), all on loopback.
type dotWorld struct {
	t     *testing.T
	ca    *dotfake.CA
	m     map[netip.Addr]netip.AddrPort
	clear *dnsfake.Server
}

func newDotWorld(t *testing.T) *dotWorld {
	t.Helper()
	ca, err := dotfake.NewCA("engine test CA")
	if err != nil {
		t.Fatal(err)
	}
	w := &dotWorld{t: t, ca: ca, m: map[netip.Addr]netip.AddrPort{}}
	w.clear = startDNS(t)
	w.m[netip.MustParseAddr("192.0.2.53")] = w.clear.AddrPort()
	return w
}

// resolver starts a DoT server at addr presenting a certificate for name
// issued by ca (the trusted test CA if nil).
func (w *dotWorld) resolver(addr netip.Addr, ca *dotfake.CA, name string) *dotfake.Server {
	w.t.Helper()
	if ca == nil {
		ca = w.ca
	}
	cert, err := ca.ValidLeaf(name)
	if err != nil {
		w.t.Fatal(err)
	}
	s, err := dotfake.Start(cert, func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, netip.MustParseAddr("203.0.113.9"))}, nil)
	})
	if err != nil {
		w.t.Fatal(err)
	}
	w.t.Cleanup(s.Close)
	w.m[addr] = s.AddrPort()
	return s
}

// harness starts the engine with the fake DNS on, the network DNS server
// 192.0.2.53 and the extra settings of cfg.
func (w *dotWorld) harness(ctrl *fakeController, mod func(*Config)) *harness {
	w.t.Helper()
	cfg := batchConfig(50)
	cfg.FakeDNS = fakeDNSAddr.String()
	cfg.DNSServers = []string{"192.0.2.53"}
	cfg.DNSUpstream = DNSUpstreamDoT
	cfg.DoTServer = &DoTServerConfig{Name: dotTestName, Addrs: []string{dotAddrA.String()}}
	if mod != nil {
		mod(&cfg)
	}
	roots := dns.NewRootStore(w.ca.Cert)
	return newHarnessOpts(w.t, cfg, ctrl, nil, options{
		dnsTimeout:        300 * time.Millisecond,
		dotRoots:          func() *dns.RootStore { return roots },
		dotConnectTimeout: time.Second,
		dotQueryTimeout:   time.Second,
		dialer: func(p upstream.ProtectFunc) upstream.Dialer {
			return netpair.RedirectDialer{Inner: upstream.NewDirect(p), Map: func(dst netip.AddrPort) netip.AddrPort {
				if to, ok := w.m[dst.Addr()]; ok {
					return to
				}
				return netpair.ToLoopbackPort(dst)
			}}
		},
	})
}

// dnsQueryTCP sends a query to the fake DNS over TCP and returns the
// answer.
func (h *harness) dnsQueryTCP(t *testing.T, id uint16) []byte {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	c, err := h.app.DialTCP(ctx, netip.AddrPortFrom(fakeDNSAddr, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	q := dnsfake.Query(id, "www.example.org.", dnsmessage.TypeA)
	if _, err := c.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(q))), q...)); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	var l [2]byte
	if _, err := io.ReadFull(c, l[:]); err != nil {
		t.Fatalf("no answer over tcp: %v", err)
	}
	resp := make([]byte, binary.BigEndian.Uint16(l[:]))
	if _, err := io.ReadFull(c, resp); err != nil {
		t.Fatal(err)
	}
	return resp
}

// upstreamEvents returns the dns_upstream events as "state/err".
func (h *harness) upstreamEvents() []string {
	var out []string
	for _, ev := range ofType(h.sink.snapshot(), "dns_upstream") {
		s, _ := ev["state"].(string)
		e, _ := ev["err"].(string)
		out = append(out, s+"/"+e)
	}
	return out
}

func TestDNSUpstreamEventJSON(t *testing.T) {
	for _, tc := range []struct{ state, err, want string }{
		{"failing", "tls_verify", `{"t":"dns_upstream","ts":1764150000500,"state":"failing","err":"tls_verify"}`},
		{"ok", "", `{"t":"dns_upstream","ts":1764150000500,"state":"ok"}`},
	} {
		if got := string(dnsUpstreamEventJSON(1764150000500, tc.state, tc.err)); got != tc.want {
			t.Errorf("got  %s\nwant %s", got, tc.want)
		}
	}
}

func rcode(resp []byte) byte { return resp[3] & 0x0f }

// TestDoTEndToEnd: with dnsUpstream dot the queries of the fake DNS, over
// UDP and TCP, go over one verified TLS connection; the app gets the
// answer of the resolver with its own ID; nothing reaches the network DNS
// in clear text.
func TestDoTEndToEnd(t *testing.T) {
	w := newDotWorld(t)
	res := w.resolver(dotAddrA, nil, dotTestName)
	h := w.harness(&fakeController{}, nil)
	r := h.dnsQuery(t, 0x0101)
	if msgID := binary.BigEndian.Uint16(r); msgID != 0x0101 || rcode(r) != 0 {
		t.Fatalf("udp answer %x", r)
	}
	r = h.dnsQueryTCP(t, 0x0202)
	if msgID := binary.BigEndian.Uint16(r); msgID != 0x0202 || rcode(r) != 0 {
		t.Fatalf("tcp answer %x", r)
	}
	if n := len(res.Queries()); n != 2 {
		t.Errorf("resolver got %d queries, want 2", n)
	}
	if accepted, hs, _, _ := res.Stats(); accepted != 1 || hs != 1 {
		t.Errorf("connections/handshakes = %d/%d, want 1/1", accepted, hs)
	}
	if n := len(w.clear.Queries()); n != 0 {
		t.Errorf("network DNS got %d queries in clear text", n)
	}
	s := h.eng.Stats()
	if s.DoTState != "ok" || s.DoTQueries != 2 || s.DoTHandshakes != 1 || s.DoTFailures != 0 ||
		s.DNSFallbacks != 0 || s.DNSQueries != 2 || s.DNSFailures != 0 {
		t.Errorf("stats %+v", s)
	}
	if !strings.Contains(s.JSON(), `"dotState":"ok"`) {
		t.Errorf("JSON %s", s.JSON())
	}
	stop(t, h.eng)
	if got := h.upstreamEvents(); len(got) != 1 || got[0] != "ok/" {
		t.Errorf("dns_upstream events %v, want [ok/]", got)
	}
	if n := len(ofType(h.sink.snapshot(), "flow_open")); n != 0 {
		t.Errorf("%d flow_open: the DoT connections are not flows", n)
	}
}

// TestDoTBadCertificateNoClearText: an untrusted certificate makes the
// queries fail with SERVFAIL; with dnsFallback absent (none) nothing is
// ever sent in clear text; with dnsFallback network the next query is.
func TestDoTBadCertificateNoClearText(t *testing.T) {
	for _, tc := range []struct {
		name   string
		ca     bool
		server string
	}{
		{"untrusted CA", false, dotTestName},
		{"wrong name", true, "other.test"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			w := newDotWorld(t)
			ca := w.ca
			if !tc.ca {
				var err error
				if ca, err = dotfake.NewCA("untrusted"); err != nil {
					t.Fatal(err)
				}
			}
			res := w.resolver(dotAddrA, ca, tc.server)
			h := w.harness(&fakeController{}, nil)
			for id := uint16(1); id <= 3; id++ {
				r := h.dnsQuery(t, id)
				if binary.BigEndian.Uint16(r) != id || rcode(r) != 2 {
					t.Fatalf("answer %x, want SERVFAIL with id %d", r, id)
				}
			}
			if n := len(w.clear.Queries()); n != 0 {
				t.Fatalf("%d queries in clear text without fallback", n)
			}
			if n := len(res.Queries()); n != 0 {
				t.Errorf("%d queries over an unverified connection", n)
			}
			s := h.eng.Stats()
			// The first query fails; the next two fail at once in the
			// hold-down window, without a socket (dotQueries counts 1).
			if s.DoTState != "failing" || s.DoTQueries != 1 || s.DoTFailures != 1 || s.DNSFailures != 3 || s.DNSFallbacks != 0 || s.DoTHandshakes != 0 {
				t.Errorf("stats %+v", s)
			}
			// Opting in to the fallback sends the next query in clear text.
			if err := h.eng.UpdateConfig(`{"dnsFallback": "network"}`); err != nil {
				t.Fatal(err)
			}
			if r := h.dnsQuery(t, 4); rcode(r) != 0 {
				t.Fatalf("fallback answer %x", r)
			}
			if n := len(w.clear.Queries()); n != 1 {
				t.Errorf("network DNS got %d queries with the fallback, want 1", n)
			}
			if s := h.eng.Stats(); s.DNSFallbacks != 1 {
				t.Errorf("dnsFallbacks = %d", s.DNSFallbacks)
			}
			stop(t, h.eng)
			if got := h.upstreamEvents(); len(got) != 1 || got[0] != "failing/tls_verify" {
				t.Errorf("dns_upstream events %v, want one failing/tls_verify", got)
			}
		})
	}
}

// TestDoTProtectRefused: the platform refuses to protect the socket: no
// connection, SERVFAIL, failing/protect.
func TestDoTProtectRefused(t *testing.T) {
	w := newDotWorld(t)
	res := w.resolver(dotAddrA, nil, dotTestName)
	h := w.harness(&fakeController{deny: true}, nil)
	if r := h.dnsQuery(t, 1); rcode(r) != 2 {
		t.Fatalf("answer %x", r)
	}
	if accepted, _, _, _ := res.Stats(); accepted != 0 {
		t.Errorf("%d connections without protection", accepted)
	}
	if s := h.eng.Stats(); s.ProtectErrors != 1 || s.DoTState != "failing" {
		t.Errorf("stats %+v", s)
	}
	stop(t, h.eng)
	if got := h.upstreamEvents(); len(got) != 1 || got[0] != "failing/protect" {
		t.Errorf("dns_upstream events %v", got)
	}
}

// TestDoTUpdateConfigAndNetworkChange: UpdateConfig switches the resolver
// without a restart (closing the old connection), then to the network
// DNS (off); OnNetworkChanged closes the DoT connection.
func TestDoTUpdateConfigAndNetworkChange(t *testing.T) {
	w := newDotWorld(t)
	a := w.resolver(dotAddrA, nil, dotTestName)
	b := w.resolver(dotAddrB, nil, dotTestName)
	h := w.harness(&fakeController{}, nil)
	h.dnsQuery(t, 1)
	h.eng.NetworkChanged()
	waitUntil(t, "connection closed on network change", func() bool { _, _, _, open := a.Stats(); return open == 0 })
	h.dnsQuery(t, 2)
	if accepted, _, _, _ := a.Stats(); accepted != 2 {
		t.Errorf("connections to a = %d, want 2 (one per network)", accepted)
	}
	if err := h.eng.UpdateConfig(`{"dotServer": {"name": "DNS.test", "addrs": ["192.0.2.2"]}}`); err != nil {
		t.Fatal(err)
	}
	waitUntil(t, "connection to the old resolver closed", func() bool { _, _, _, open := a.Stats(); return open == 0 })
	h.dnsQuery(t, 3)
	if len(a.Queries()) != 2 || len(b.Queries()) != 1 {
		t.Errorf("queries a/b = %d/%d, want 2/1", len(a.Queries()), len(b.Queries()))
	}
	if err := h.eng.UpdateConfig(`{"dnsUpstream": "network"}`); err != nil {
		t.Fatal(err)
	}
	waitUntil(t, "DoT closed", func() bool { _, _, _, open := b.Stats(); return open == 0 })
	h.dnsQuery(t, 4)
	if n := len(w.clear.Queries()); n != 1 {
		t.Errorf("network DNS got %d queries", n)
	}
	if s := h.eng.Stats(); s.DoTState != "off" {
		t.Errorf("dotState %s", s.DoTState)
	}
	// A resolver with a non-literal address is invalid and changes
	// nothing.
	if err := h.eng.UpdateConfig(`{"dnsUpstream": "dot", "dotServer": {"name": "dns.test", "addrs": ["dns.test"]}}`); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("invalid update: %v", err)
	}
	if c := h.eng.Config(); c.DNSUpstream != DNSUpstreamNetwork || c.DoTServer.Addrs[0] != "192.0.2.2" {
		t.Errorf("config changed by an invalid update: %+v", c)
	}
	stop(t, h.eng)
	// ok, idle (network change), ok, idle (new resolver), ok, off.
	want := []string{"ok/", "idle/", "ok/", "idle/", "ok/", "off/"}
	if got := h.upstreamEvents(); strings.Join(got, ",") != strings.Join(want, ",") {
		t.Errorf("dns_upstream events %v, want %v", got, want)
	}
}

// TestDoTWarnLogsHaveNoResolver: at warn and above the logs never name the
// resolver nor its addresses, only the error class.
func TestDoTWarnLogsHaveNoResolver(t *testing.T) {
	w := newDotWorld(t)
	other, err := dotfake.NewCA("untrusted")
	if err != nil {
		t.Fatal(err)
	}
	w.resolver(dotAddrA, other, dotTestName)
	h := w.harness(&fakeController{}, nil)
	h.dnsQuery(t, 1)
	stop(t, h.eng)
	logs := h.logs.String()
	if !strings.Contains(logs, "level=WARN") || !strings.Contains(logs, "tls_verify") {
		t.Fatalf("expected a warn line with the class:\n%s", logs)
	}
	for _, line := range strings.Split(logs, "\n") {
		if !strings.Contains(line, "level=WARN") && !strings.Contains(line, "level=ERROR") {
			continue
		}
		if ipv4RE.MatchString(line) || ipv6RE.MatchString(line) || strings.Contains(line, dotTestName) {
			t.Errorf("warn/error log line names the resolver: %s", line)
		}
	}
}

// TestDoTStartEmitsNoEvent: the initial state is not an event; a resolver
// that is never used stays idle.
func TestDoTStartEmitsNoEvent(t *testing.T) {
	w := newDotWorld(t)
	h := w.harness(&fakeController{}, nil)
	if s := h.eng.Stats(); s.DoTState != "idle" {
		t.Errorf("dotState %s", s.DoTState)
	}
	stop(t, h.eng)
	if got := h.upstreamEvents(); len(got) != 0 {
		t.Errorf("dns_upstream events at start: %v", got)
	}
	// Network mode: off.
	h2 := w.harness(&fakeController{}, func(c *Config) { c.DNSUpstream = DNSUpstreamNetwork })
	if s := h2.eng.Stats(); s.DoTState != "off" {
		t.Errorf("network mode: dotState %s", s.DoTState)
	}
	if !bytes.Contains([]byte(StoppedStats().JSON()), []byte(`"dotState":"off"`)) {
		t.Error("stopped stats without dotState off")
	}
}
