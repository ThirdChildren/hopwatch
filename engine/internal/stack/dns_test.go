// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"bytes"
	"cmp"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// The fake DNS of the tests (as in HopVpnService) and the address of the
// DNS server of the "network", served by a dnsfake server on loopback.
var (
	fakeDNS   = netip.MustParseAddr("10.111.222.2")
	netDNS    = netip.MustParseAddr("192.0.2.53")
	netDNSAlt = netip.MustParseAddr("192.0.2.54")
)

// recordingDialer remembers every destination it is asked for and sends
// the network DNS servers to their dnsfake servers, everything else to
// loopback on the same port.
type recordingDialer struct {
	inner upstream.Dialer
	deny  atomic.Bool

	mu   sync.Mutex
	dsts []netip.AddrPort
	dns  map[netip.Addr]netip.AddrPort
}

func newRecordingDialer(dnsMap map[netip.Addr]netip.AddrPort) *recordingDialer {
	d := &recordingDialer{dns: dnsMap}
	d.inner = upstream.NewDirect(func(int) bool { return !d.deny.Load() })
	return d
}

func (d *recordingDialer) target(dst netip.AddrPort) netip.AddrPort {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.dsts = append(d.dsts, dst)
	if to, ok := d.dns[dst.Addr()]; ok && dst.Port() == 53 {
		return to
	}
	return netpair.ToLoopbackPort(dst)
}

func (d *recordingDialer) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.inner.DialTCP(ctx, d.target(dst))
}

func (d *recordingDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	return d.inner.DialUDP(ctx, d.target(dst))
}

func (d *recordingDialer) dialed() []netip.AddrPort {
	d.mu.Lock()
	defer d.mu.Unlock()
	return append([]netip.AddrPort(nil), d.dsts...)
}

// dnsEnv is a flow env with the fake DNS on, relaying to the network DNS
// server(s) served by srv.
type dnsEnv struct {
	*env
	rec    *flowRecorder
	dialer *recordingDialer
	fwd    *dns.NetworkForwarder
	relay  *dns.Relay
	obs    *dns.Observer
	dnsEvs *dnsRecorder
}

// dnsRecorder collects the dns events.
type dnsRecorder struct {
	mu  sync.Mutex
	evs []dns.Event
}

func (r *dnsRecorder) emit(ev *dns.Event) {
	r.mu.Lock()
	r.evs = append(r.evs, *ev)
	r.mu.Unlock()
}

func (r *dnsRecorder) events() []dns.Event {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]dns.Event(nil), r.evs...)
}

// newObserver returns an observer with a cache, a set of ECH public names,
// the configured fronts and its events recorded.
func newObserver(fronts ...string) (*dns.Observer, *dnsRecorder) {
	rec := &dnsRecorder{}
	return dns.NewObserver(dns.ObserverConfig{
		Cache: dns.NewCache(0, nil), ECHNames: dns.NewECHNames(0, nil),
		Fronts: dns.NewFronts(fronts), Emit: rec.emit,
	}), rec
}

func newDNSEnv(t *testing.T, servers map[netip.Addr]*dnsfake.Server) *dnsEnv {
	t.Helper()
	return newDNSEnvCfg(t, servers, Config{})
}

// newDNSEnvCfg is newDNSEnv with the limits of cfg.
func newDNSEnvCfg(t *testing.T, servers map[netip.Addr]*dnsfake.Server, cfg Config) *dnsEnv {
	t.Helper()
	m := map[netip.Addr]netip.AddrPort{}
	var addrs []netip.Addr
	for a, s := range servers {
		m[a] = s.AddrPort()
		addrs = append(addrs, a)
	}
	d := newRecordingDialer(m)
	// The counters of the env exist only once the stack does; no dial
	// happens before.
	var cnt atomic.Pointer[Counters]
	fwd := dns.NewNetworkForwarder(d, 300*time.Millisecond, func(dst netip.AddrPort, err error) {
		cnt.Load().CountDialError(dst, err)
	})
	fwd.SetServers(addrs)
	obs, dnsEvs := newObserver()
	if cfg.Names != nil {
		obs, dnsEvs = cfg.Names, nil
	}
	relay, err := dns.NewRelay(dns.Config{Forwarder: fwd, Observer: obs,
		OwnerUID: func(proto int, src, dst netip.AddrPort) int32 { return 1051 }})
	if err != nil {
		t.Fatal(err)
	}
	cfg.Dialer, cfg.FakeDNS, cfg.DNS, cfg.Names = d, fakeDNS, relay, obs
	e, rec, _ := newFlowEnv(t, cfg, 10*time.Millisecond)
	cnt.Store(e.cnt)
	return &dnsEnv{env: e, rec: rec, dialer: d, fwd: fwd, relay: relay, obs: obs, dnsEvs: dnsEvs}
}

func startDNS(t *testing.T, h dnsfake.Handler) *dnsfake.Server {
	t.Helper()
	s, err := dnsfake.Start(h)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

func aAnswer(q []byte) []byte {
	return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.A("www.example.org.", 60, netip.MustParseAddr("203.0.113.7"))}, nil)
}

// udpQuery sends q from the app to the fake DNS and returns the answer, or
// nil after wait.
func (e *dnsEnv) udpQuery(t *testing.T, port uint16, q []byte, wait time.Duration) []byte {
	t.Helper()
	c, err := e.app.DialUDP(netip.AddrPortFrom(fakeDNS, port))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write(q); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(wait))
	buf := make([]byte, 65535)
	n, err := c.Read(buf)
	if err != nil {
		return nil
	}
	return buf[:n]
}

// TestFakeDNSUDP: the query reaches the network DNS server unchanged, the
// answer reaches the app unchanged, and none of it is a flow; nothing is
// dialed towards the fake DNS.
func TestFakeDNSUDP(t *testing.T) {
	srv := startDNS(t, aAnswer)
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	q := dnsfake.Query(0xabcd, "www.example.org.", dnsmessage.TypeA)
	got := e.udpQuery(t, 53, q, 3*time.Second)
	if !bytes.Equal(got, aAnswer(q)) {
		t.Fatalf("app got %x, want %x", got, aAnswer(q))
	}
	if qs := srv.Queries(); len(qs) != 1 || !bytes.Equal(qs[0], q) {
		t.Errorf("server got %x, want %x", qs, q)
	}
	if evs := e.rec.events(); len(evs) != 0 {
		t.Errorf("flow events for a fake DNS query: %+v", evs)
	}
	if e.cnt.UDPOpened.Load() != 0 || e.cnt.UDPActive.Load() != 0 {
		t.Error("the fake DNS query counted as a UDP flow")
	}
	if e.relay.Queries() != 1 || e.relay.Failures() != 0 {
		t.Errorf("queries/failures = %d/%d", e.relay.Queries(), e.relay.Failures())
	}
	assertNoDialToFakeDNS(t, e.dialer)
}

func assertNoDialToFakeDNS(t *testing.T, d *recordingDialer) {
	t.Helper()
	for _, dst := range d.dialed() {
		if dst.Addr() == fakeDNS {
			t.Errorf("dialed the fake DNS: %v", dst)
		}
	}
}

// TestFakeDNSTCP: two queries on the same TCP connection, relayed over TCP
// to the same server; a network change does not end the session.
func TestFakeDNSTCP(t *testing.T) {
	srv := startDNS(t, aAnswer)
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	c, err := e.dialTCP(netip.AddrPortFrom(fakeDNS, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	for i, id := range []uint16{1, 2} {
		if i == 1 {
			e.st.ResetUpstream()
		}
		q := dnsfake.Query(id, "www.example.org.", dnsmessage.TypeA)
		if _, err := c.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(q))), q...)); err != nil {
			t.Fatal(err)
		}
		_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
		var l [2]byte
		if _, err := io.ReadFull(c, l[:]); err != nil {
			t.Fatalf("query %d: %v", id, err)
		}
		resp := make([]byte, binary.BigEndian.Uint16(l[:]))
		if _, err := io.ReadFull(c, resp); err != nil || !bytes.Equal(resp, aAnswer(q)) {
			t.Fatalf("query %d: answer %x, %v", id, resp, err)
		}
	}
	if srv.TCPConns() != 2 || len(srv.Queries()) != 2 {
		t.Errorf("server: %d tcp connections, %d queries; want 2, 2", srv.TCPConns(), len(srv.Queries()))
	}
	if evs := e.rec.events(); len(evs) != 0 || e.cnt.TCPOpened.Load() != 0 {
		t.Errorf("flow events for fake DNS over TCP: %+v", evs)
	}
	assertNoDialToFakeDNS(t, e.dialer)
}

// TestFakeDNSRejects: TCP to 853 (and any other port) gets a RST at once,
// UDP to another port is dropped; nothing is dialed.
func TestFakeDNSRejects(t *testing.T) {
	srv := startDNS(t, aAnswer)
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	for _, port := range []uint16{853, 80} {
		start := time.Now()
		c, err := e.dialTCP(netip.AddrPortFrom(fakeDNS, port))
		if err == nil {
			_ = c.Close()
			t.Fatalf("port %d: connected", port)
		}
		if el := time.Since(start); el > 100*time.Millisecond {
			t.Errorf("port %d: RST after %v, want < 100 ms", port, el)
		}
		if !errors.Is(err, syscall.ECONNREFUSED) && !isConnRefused(err) {
			t.Errorf("port %d: %v, want connection refused", port, err)
		}
	}
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)
	if got := e.udpQuery(t, 5353, q, 200*time.Millisecond); got != nil {
		t.Errorf("answer on udp/5353: %x", got)
	}
	if n := e.cnt.DNSRejected.Load(); n != 3 {
		t.Errorf("DNSRejected = %d, want 3", n)
	}
	if len(srv.Queries()) != 0 || len(e.dialer.dialed()) != 0 {
		t.Errorf("rejected traffic went out: %d queries, dials %v", len(srv.Queries()), e.dialer.dialed())
	}
	if evs := e.rec.events(); len(evs) != 0 {
		t.Errorf("flow events: %+v", evs)
	}
}

// TestFakeDNSTCPLimit: TCP sessions to the fake DNS have their own limit
// (beyond it: RST, counted in DNSRejected) and do not take the slots of
// the UDP associations.
func TestFakeDNSTCPLimit(t *testing.T) {
	srv := startDNS(t, aAnswer)
	e := newDNSEnvCfg(t, map[netip.Addr]*dnsfake.Server{netDNS: srv}, Config{MaxDNSTCPSessions: 2, MaxUDPAssociations: 1})
	var held []net.Conn
	for range 2 {
		c, err := e.dialTCP(netip.AddrPortFrom(fakeDNS, 53))
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = c.Close() }()
		held = append(held, c)
	}
	waitFor(t, "two sessions", 3*time.Second, func() bool {
		e.st.mu.Lock()
		defer e.st.mu.Unlock()
		return e.st.dnsTCP == 2
	})
	if c, err := e.dialTCP(netip.AddrPortFrom(fakeDNS, 53)); err == nil {
		_ = c.Close()
		t.Fatal("third TCP session accepted")
	}
	if n := e.cnt.DNSRejected.Load(); n != 1 {
		t.Errorf("DNSRejected = %d, want 1", n)
	}
	// The only UDP slot is still free for a query.
	q := dnsfake.Query(8, "www.example.org.", dnsmessage.TypeA)
	if got := e.udpQuery(t, 53, q, 3*time.Second); !bytes.Equal(got, aAnswer(q)) {
		t.Fatalf("udp query with two TCP sessions open: %x", got)
	}
	if n := e.cnt.UDPDropped.Load(); n != 0 {
		t.Errorf("UDPDropped = %d", n)
	}
	// A slot freed by a closed session is reused.
	_ = held[0].Close()
	waitFor(t, "slot freed", 3*time.Second, func() bool {
		e.st.mu.Lock()
		defer e.st.mu.Unlock()
		return e.st.dnsTCP == 1
	})
	c, err := e.dialTCP(netip.AddrPortFrom(fakeDNS, 53))
	if err != nil {
		t.Fatalf("after a close: %v", err)
	}
	_ = c.Close()
}

// isConnRefused matches the error of gonet for a RST during the handshake.
func isConnRefused(err error) bool {
	var oe *net.OpError
	return errors.As(err, &oe) && oe.Err != nil && oe.Err.Error() == "connection was refused"
}

// TestFakeDNSServFail: without a server, or with protection refused, the
// app gets a SERVFAIL with the ID of its query; the refused protection is
// counted like for the flows.
func TestFakeDNSServFail(t *testing.T) {
	srv := startDNS(t, aAnswer)
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	e.dialer.deny.Store(true)
	q := dnsfake.Query(0x5151, "www.example.org.", dnsmessage.TypeA)
	got := e.udpQuery(t, 53, q, 3*time.Second)
	var p dnsmessage.Parser
	h, err := p.Start(got)
	if err != nil || h.ID != 0x5151 || h.RCode != dnsmessage.RCodeServerFailure {
		t.Fatalf("answer %x (%v), want SERVFAIL", got, err)
	}
	if n := e.cnt.ProtectErrors.Load(); n != 1 {
		t.Errorf("ProtectErrors = %d, want 1", n)
	}
	e.dialer.deny.Store(false)
	e.fwd.SetServers(nil)
	if got := e.udpQuery(t, 53, q, 3*time.Second); got == nil || got[3]&0x0f != 2 {
		t.Errorf("no servers: %x", got)
	}
	if e.relay.Failures() != 2 || len(srv.Queries()) != 0 {
		t.Errorf("failures %d, server queries %d", e.relay.Failures(), len(srv.Queries()))
	}
}

// TestFakeDNSStopInFlight: Stop with a query waiting for a silent server
// returns at once and leaves no goroutine (goleak in TestMain).
func TestFakeDNSStopInFlight(t *testing.T) {
	silent := startDNS(t, nil)
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: silent})
	c, err := e.app.DialUDP(netip.AddrPortFrom(fakeDNS, 53))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = c.Close() }()
	if _, err := c.Write(dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "query at the server", 3*time.Second, func() bool { return len(silent.Queries()) == 1 })
	start := time.Now()
	e.close()
	if el := time.Since(start); el > time.Second {
		t.Errorf("Close took %v", el)
	}
}

// echHello returns a ClientHello with a real ECH extension built by
// crypto/tls from list: its outer server_name is the public name.
func echHello(t *testing.T, list []byte) []byte {
	t.Helper()
	return tlsClientHello(t, &tls.Config{
		ServerName: "secret.example.org", MinVersion: tls.VersionTLS13, NextProtos: []string{"h2"},
		EncryptedClientHelloConfigList: list,
	})
}

func echList(t *testing.T, publicName string) []byte {
	t.Helper()
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return dnsfake.ECHConfigList(dnsfake.ECHConfig(dnsfake.ECHVersion, key.PublicKey().Bytes(), publicName))
}

// TestECHFlowNames: after an HTTPS answer that publishes the ECH public
// name cover.example, a flow whose ClientHello has ECH with that outer name
// reports echFront and sniOuter and no domain; with a public name not seen
// in DNS the outer name becomes the domain as sni_outer, and sniOuter
// (ADR-075).
func TestECHFlowNames(t *testing.T) {
	known := echList(t, "cover.example")
	srv := startDNS(t, func(q []byte) []byte {
		return dnsfake.Reply(q, []dnsmessage.Resource{dnsfake.HTTPS("secret.example.org.", 300, known)}, nil)
	})
	e := newDNSEnv(t, map[netip.Addr]*dnsfake.Server{netDNS: srv})
	if got := e.udpQuery(t, 53, dnsfake.Query(9, "secret.example.org.", dnsmessage.TypeHTTPS), 3*time.Second); got == nil {
		t.Fatal("no HTTPS answer")
	}
	waitFor(t, "ech public name", 3*time.Second, func() bool { return e.obs.Front("cover.example") == dns.FrontLearned })

	tcpSrv := echoTCP(t)
	for _, tc := range []struct {
		list      []byte
		wantFront string
		wantName  string
		wantSrc   string
	}{
		{known, "cover.example", "", ""},
		{echList(t, "unknown-front.example"), "", "unknown-front.example", flow.DomainSNIOuter},
	} {
		before := len(e.rec.ofKind(flow.KindClose))
		c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, tcpSrv.Port()))
		if err != nil {
			t.Fatal(err)
		}
		echoOnce(t, c, echHello(t, tc.list), 1)
		waitFor(t, "flow_close", 3*time.Second, func() bool { return len(e.rec.ofKind(flow.KindClose)) == before+1 })
		id := e.rec.ofKind(flow.KindClose)[before].ID
		var m flow.Meta
		for _, ev := range e.rec.events() {
			if ev.ID != id {
				continue
			}
			if ev.Meta.DomainSrc != "" {
				m.Domain, m.DomainSrc = ev.Meta.Domain, ev.Meta.DomainSrc
			}
			if ev.Meta.HasTLS {
				m.ALPN, m.ECH, m.HasTLS = ev.Meta.ALPN, ev.Meta.ECH, true
			}
			if ev.Meta.ECHFront != "" {
				m.ECHFront = ev.Meta.ECHFront
			}
			if ev.Meta.SNIOuter != "" {
				m.SNIOuter = ev.Meta.SNIOuter
			}
		}
		if outer := cmp.Or(tc.wantFront, tc.wantName); m.SNIOuter != outer || !m.ECH || m.ECHFront != tc.wantFront || m.Domain != tc.wantName || m.DomainSrc != tc.wantSrc || m.ALPN != "h2" {
			t.Errorf("flow meta %+v, want front %q name %q (%s)", m, tc.wantFront, tc.wantName, tc.wantSrc)
		}
	}
}
