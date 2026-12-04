// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"bytes"
	"crypto/tls"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"
	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// helloConn records what a TLS client writes and fails every read, so the
// handshake stops after the ClientHello.
type helloConn struct{ buf bytes.Buffer }

func (c *helloConn) Read([]byte) (int, error)         { return 0, io.EOF }
func (c *helloConn) Write(p []byte) (int, error)      { return c.buf.Write(p) }
func (c *helloConn) Close() error                     { return nil }
func (c *helloConn) LocalAddr() net.Addr              { return &net.TCPAddr{} }
func (c *helloConn) RemoteAddr() net.Addr             { return &net.TCPAddr{} }
func (c *helloConn) SetDeadline(time.Time) error      { return nil }
func (c *helloConn) SetReadDeadline(time.Time) error  { return nil }
func (c *helloConn) SetWriteDeadline(time.Time) error { return nil }

func tlsClientHello(t *testing.T, cfg *tls.Config) []byte {
	t.Helper()
	c := &helloConn{}
	_ = tls.Client(c, cfg).Handshake()
	if c.buf.Len() == 0 {
		t.Fatal("no ClientHello")
	}
	return c.buf.Bytes()
}

// writeInPieces writes data in n pieces with a pause between them, so each
// piece travels in its own segments.
func writeInPieces(t *testing.T, c net.Conn, data []byte, n int) {
	t.Helper()
	step := (len(data) + n - 1) / n
	for i := 0; i < len(data); i += step {
		if _, err := c.Write(data[i:min(i+step, len(data))]); err != nil {
			t.Fatalf("write: %v", err)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// echoOnce sends data through an echo flow, reads it back and closes.
func echoOnce(t *testing.T, c net.Conn, data []byte, pieces int) {
	t.Helper()
	done := make(chan error, 1)
	go func() {
		_, err := io.ReadFull(c, make([]byte, len(data)))
		done <- err
	}()
	writeInPieces(t, c, data, pieces)
	if err := <-done; err != nil {
		t.Fatalf("echo: %v", err)
	}
	_ = c.Close()
}

// flowMeta folds the metadata of every event of the only flow.
func flowMeta(t *testing.T, rec *flowRecorder) flow.Meta {
	t.Helper()
	waitFor(t, "flow_close", 3*time.Second, func() bool { return len(rec.ofKind(flow.KindClose)) == 1 })
	var m flow.Meta
	for _, ev := range rec.events() {
		if ev.Meta.DomainSrc != "" {
			m.Domain, m.DomainSrc = ev.Meta.Domain, ev.Meta.DomainSrc
		}
		if ev.Meta.HasTLS {
			m.ALPN, m.ECH, m.HasTLS = ev.Meta.ALPN, ev.Meta.ECH, true
		}
	}
	return m
}

// TestTCPFlowSNI: a large ClientHello sent in three pieces names the flow
// with a flow_update (sni, first ALPN, no ECH); the bytes reach the
// upstream unchanged.
func TestTCPFlowSNI(t *testing.T) {
	protos := []string{"h2", "http/1.1"}
	for i := range 12 {
		protos = append(protos, strings.Repeat(string(rune('a'+i)), 200))
	}
	hello := tlsClientHello(t, &tls.Config{ServerName: "www.example.org", NextProtos: protos})
	if len(hello) < 2*1460 {
		t.Fatalf("ClientHello of %d bytes fits in two segments", len(hello))
	}
	srv := echoTCP(t)
	e, rec, _ := newFlowEnv(t, Config{}, 10*time.Millisecond)
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, srv.Port()))
	if err != nil {
		t.Fatal(err)
	}
	echoOnce(t, c, hello, 3)
	want := flow.Meta{Domain: "www.example.org", DomainSrc: flow.DomainSNI, ALPN: "h2", HasTLS: true}
	if m := flowMeta(t, rec); m != want {
		t.Fatalf("metadata %+v, want %+v", m, want)
	}
	if opens := rec.ofKind(flow.KindOpen); len(opens) != 1 || opens[0].Meta.DomainSrc != "" {
		t.Errorf("flow_open carries a name: %+v", opens)
	}
	if cl := rec.ofKind(flow.KindClose)[0]; cl.Up != int64(len(hello)) || cl.Down != int64(len(hello)) {
		t.Errorf("flow_close %+v, want %d bytes each way", cl, len(hello))
	}
}

// TestTCPFlowHTTPHost: on port 80 only the Host header names the flow;
// neither the method nor the path appears in any event.
func TestTCPFlowHTTPHost(t *testing.T) {
	srv := echoTCP(t)
	dialer := netpair.RedirectDialer{
		Inner: upstream.NewDirect(allowAll),
		Map: func(dst netip.AddrPort) netip.AddrPort {
			return netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), srv.Port())
		},
	}
	e, rec, _ := newFlowEnv(t, Config{Dialer: dialer}, 10*time.Millisecond)
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, 80))
	if err != nil {
		t.Fatal(err)
	}
	req := []byte("GET /private/path?q=secret HTTP/1.1\r\nUser-Agent: test\r\nHost: www.Example.org:80\r\n\r\n")
	echoOnce(t, c, req, 2)
	if m := flowMeta(t, rec); m != (flow.Meta{Domain: "www.example.org", DomainSrc: flow.DomainHTTP}) {
		t.Fatalf("metadata %+v", m)
	}
	for _, ev := range rec.events() {
		js := string(ev.AppendJSON(nil))
		if strings.Contains(js, "private") || strings.Contains(js, "secret") || strings.Contains(js, "GET") {
			t.Errorf("event leaks the request line: %s", js)
		}
	}
}

// TestServerFirstNoDelay: when the server speaks first (a banner), the
// app gets it at once: nothing waits for the app's first byte.
func TestServerFirstNoDelay(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	t.Cleanup(func() { _ = ln.Close(); wg.Wait() })
	wg.Add(1)
	go func() {
		defer wg.Done()
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		if _, err := conn.Write([]byte("220 banner ready\r\n")); err != nil {
			return
		}
		_, _ = io.Copy(conn, conn)
	}()
	e, rec, _ := newFlowEnv(t, Config{}, 10*time.Millisecond)
	start := time.Now()
	c, err := e.dialTCP(netip.AddrPortFrom(remoteV4, ln.Addr().(*net.TCPAddr).AddrPort().Port()))
	if err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	banner := make([]byte, len("220 banner ready\r\n"))
	if _, err := io.ReadFull(c, banner); err != nil {
		t.Fatalf("banner: %v", err)
	}
	if d := time.Since(start); d > 500*time.Millisecond {
		t.Errorf("banner after %v", d)
	}
	_ = c.SetReadDeadline(time.Time{})
	echoOnce(t, c, []byte("EHLO client.example\r\n"), 1)
	if m := flowMeta(t, rec); m != (flow.Meta{}) {
		t.Errorf("server-first flow named: %+v", m)
	}
}

// TestNameFlow: priority sni > http > dns > sni_outer; with ECH the outer
// name is an echFront if it is a known ECH public name, else it only names
// a flow without a name, as sni_outer (ADR-042, ADR-066 updated on
// 2026-12-03).
func TestNameFlow(t *testing.T) {
	tr := flow.NewTracker(&flowRecorder{}, flow.Options{UpdateInterval: time.Hour})
	defer tr.Close(flow.ReasonStop)
	open := func(domain, src string) *flow.Record {
		return tr.Open(flow.Open{Proto: flow.ProtoTCP, Meta: flow.Meta{Domain: domain, DomainSrc: src}})
	}
	isFront := func(name string) bool { return name == "cover.example" }
	for _, tc := range []struct {
		name      string
		dns       string
		res       sniff.Result
		want      string
		wantSrc   string
		wantTLS   bool
		wantECH   bool
		wantALPN  string
		wantFront string
	}{
		{"sni over dns", "dns.example", sniff.Result{Proto: sniff.TLS, Host: "sni.example", ALPN: "h2"}, "sni.example", flow.DomainSNI, true, false, "h2", ""},
		{"sni without dns", "", sniff.Result{Proto: sniff.TLS, Host: "sni.example"}, "sni.example", flow.DomainSNI, true, false, "", ""},
		{"no ech, front name is sni", "", sniff.Result{Proto: sniff.TLS, Host: "cover.example"}, "cover.example", flow.DomainSNI, true, false, "", ""},
		{"ech keeps dns", "dns.example", sniff.Result{Proto: sniff.TLS, Host: "public.example", ECH: true}, "dns.example", flow.DomainDNS, true, true, "", ""},
		{"ech outer name without dns", "", sniff.Result{Proto: sniff.TLS, Host: "public.example", ECH: true, ALPN: "h3"}, "public.example", flow.DomainSNIOuter, true, true, "h3", ""},
		{"ech front without dns", "", sniff.Result{Proto: sniff.TLS, Host: "cover.example", ECH: true, ALPN: "h2"}, "", "", true, true, "h2", "cover.example"},
		{"ech front keeps dns", "dns.example", sniff.Result{Proto: sniff.TLS, Host: "cover.example", ECH: true}, "dns.example", flow.DomainDNS, true, true, "", "cover.example"},
		{"tls without sni", "dns.example", sniff.Result{Proto: sniff.TLS}, "dns.example", flow.DomainDNS, true, false, "", ""},
		{"http over dns", "dns.example", sniff.Result{Proto: sniff.HTTP, Host: "http.example"}, "http.example", flow.DomainHTTP, false, false, "", ""},
		{"http without host", "dns.example", sniff.Result{Proto: sniff.HTTP}, "dns.example", flow.DomainDNS, false, false, "", ""},
		{"unknown", "", sniff.Result{}, "", "", false, false, "", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			src := ""
			if tc.dns != "" {
				src = flow.DomainDNS
			}
			r := open(tc.dns, src)
			nameFlow(r, tc.res, isFront)
			m := r.Meta()
			if m.Domain != tc.want || m.DomainSrc != tc.wantSrc || m.HasTLS != tc.wantTLS || m.ECH != tc.wantECH ||
				m.ALPN != tc.wantALPN || m.ECHFront != tc.wantFront {
				t.Fatalf("meta %+v", m)
			}
		})
	}
	// Without the relay (fake DNS off) no name is a known front.
	r := open("", "")
	nameFlow(r, sniff.Result{Proto: sniff.TLS, Host: "cover.example", ECH: true}, nil)
	if m := r.Meta(); m.DomainSrc != flow.DomainSNIOuter || m.ECHFront != "" {
		t.Fatalf("meta without relay %+v", m)
	}
}
