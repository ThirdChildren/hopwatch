// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

import (
	"bytes"
	"crypto/tls"
	"math/rand/v2"
	"strings"
	"testing"
)

// TestRealClientHello: crypto/tls ClientHellos (TLS 1.2 and 1.3, with the
// default post-quantum key share) give the server_name in lower case and
// the first ALPN value, without ECH.
func TestRealClientHello(t *testing.T) {
	for _, tc := range []struct {
		name string
		cfg  *tls.Config
		host string
		alpn string
	}{
		{"tls13-h2", &tls.Config{ServerName: "www.Example.org", NextProtos: []string{"h2", "http/1.1"}}, "www.example.org", "h2"},
		{"tls12-no-alpn", &tls.Config{ServerName: "api.example.net", MaxVersion: tls.VersionTLS12}, "api.example.net", ""},
		{"ip-literal", &tls.Config{ServerName: "203.0.113.5", InsecureSkipVerify: true}, "", ""},
		{"big", &tls.Config{ServerName: "big.example.org", NextProtos: bigALPN()}, "big.example.org", "h2"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			hello := clientHello(t, tc.cfg)
			res, done := ParseClientHello(hello)
			want := Result{Proto: TLS, Host: tc.host, ALPN: tc.alpn}
			if !done || res != want {
				t.Fatalf("ParseClientHello = %+v, %v; want %+v, true", res, done, want)
			}
			if r, d := feedChunks(443, hello); !d || r != want {
				t.Errorf("Sniffer = %+v, %v; want %+v", r, d, want)
			}
		})
	}
}

// TestSplitClientHello: a large ClientHello split into 2 and 3 chunks at
// every offset, and reframed into 2 and 3 TLS records (each also split),
// gives the same result; before the last byte the outcome is never final.
func TestSplitClientHello(t *testing.T) {
	hello := clientHello(t, &tls.Config{ServerName: "big.example.org", NextProtos: bigALPN()})
	if len(hello) < 3*1460 {
		t.Fatalf("ClientHello of %d bytes is not large", len(hello))
	}
	want := Result{Proto: TLS, Host: "big.example.org", ALPN: "h2"}
	forms := map[string][]byte{
		"one record":    hello,
		"two records":   reframe(t, hello, 1000),
		"three records": reframe(t, hello, 3, 2500),
	}
	for name, data := range forms {
		for i := 1; i < len(data); i++ {
			if res, done := feedChunks(443, data, i); !done || res != want {
				t.Fatalf("%s, cut at %d: %+v, %v", name, i, res, done)
			}
		}
		for i := 1; i < len(data); i += 97 {
			for j := i + 1; j < len(data); j += 89 {
				if res, done := feedChunks(443, data, i, j); !done || res != want {
					t.Fatalf("%s, cuts at %d and %d: %+v, %v", name, i, j, res, done)
				}
			}
		}
		s := New(443)
		if s.Feed(data[:len(data)-1]) {
			t.Fatalf("%s: final outcome before the last byte: %+v", name, s.Result())
		}
		if !s.Feed(data[len(data)-1:]) || s.Result() != want {
			t.Fatalf("%s: last byte: %+v", name, s.Result())
		}
	}
}

// TestTruncatedClientHello: every proper prefix needs more bytes.
func TestTruncatedClientHello(t *testing.T) {
	hello := clientHello(t, &tls.Config{ServerName: "www.example.org"})
	for i := 1; i < len(hello); i++ {
		if res, done := ParseClientHello(hello[:i]); done {
			t.Fatalf("prefix of %d/%d bytes: final %+v", i, len(hello), res)
		}
	}
}

// TestECHClientHello: a real ECH ClientHello from crypto/tls reports ECH
// with the public name as the (outer) server_name; a synthetic one (as a
// GREASE ECH looks) too.
func TestECHClientHello(t *testing.T) {
	hello := clientHello(t, &tls.Config{
		ServerName:                     "secret.example.org",
		MinVersion:                     tls.VersionTLS13,
		NextProtos:                     []string{"h2"},
		EncryptedClientHelloConfigList: echConfigList(t, "public.example.net"),
	})
	res, done := ParseClientHello(hello)
	if !done || res.Proto != TLS || !res.ECH || res.Host != "public.example.net" {
		t.Fatalf("real ECH: %+v, %v", res, done)
	}
	if bytes.Contains(hello, []byte("secret.example.org")) {
		t.Fatal("the inner name is in clear: ECH not used")
	}

	syn := buildHello([]ext{sniExt("www.example.org"), echExt(), alpnExt("h2")})
	want := Result{Proto: TLS, Host: "www.example.org", ALPN: "h2", ECH: true}
	if res, done := ParseClientHello(syn); !done || res != want {
		t.Fatalf("synthetic ECH: %+v, %v; want %+v", res, done, want)
	}
}

// TestSyntheticClientHello covers the corners of the extension parsing.
func TestSyntheticClientHello(t *testing.T) {
	long := strings.Repeat("a", 64) + ".example.org"
	for _, tc := range []struct {
		name string
		exts []ext
		want Result
	}{
		{"no extensions", nil, Result{Proto: TLS}},
		{"empty extensions", []ext{}, Result{Proto: TLS}},
		{"trailing dot", []ext{sniExt("www.example.org.")}, Result{Proto: TLS, Host: "www.example.org"}},
		{"ipv4 literal", []ext{sniExt("192.0.2.1")}, Result{Proto: TLS}},
		{"ipv6 literal", []ext{sniExt("2001:db8::1")}, Result{Proto: TLS}},
		{"label too long", []ext{sniExt(long)}, Result{Proto: TLS}},
		{"bad character", []ext{sniExt("www.exa mple.org")}, Result{Proto: TLS}},
		{"empty label", []ext{sniExt("www..org")}, Result{Proto: TLS}},
		{"first sni wins", []ext{sniExt("a.example"), sniExt("b.example")}, Result{Proto: TLS, Host: "a.example"}},
		{"non-printable alpn", []ext{alpnExt("h\x002")}, Result{Proto: TLS}},
		{"empty alpn list", []ext{{extALPN, []byte{0, 0}}}, Result{Proto: TLS}},
		{"malformed sni", []ext{{extServerName, []byte{0, 9, 0, 0, 3, 'a'}}}, Result{Proto: TLS}},
		{"other name type", []ext{{extServerName, []byte{0, 4, 1, 0, 1, 'a'}}}, Result{Proto: TLS}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			res, done := ParseClientHello(buildHello(tc.exts))
			if !done || res != tc.want {
				t.Fatalf("got %+v, %v; want %+v", res, done, tc.want)
			}
		})
	}
}

// TestMalformedClientHello: malformed or foreign data gives a final
// Unknown outcome, never a name.
func TestMalformedClientHello(t *testing.T) {
	good := buildHello([]ext{sniExt("www.example.org")})
	mutate := func(f func(b []byte) []byte) []byte {
		return f(append([]byte(nil), good...))
	}
	for name, data := range map[string][]byte{
		"application data":  {0x17, 3, 3, 0, 5, 1, 2, 3, 4, 5},
		"sslv2":             {0x80, 0x2e, 1, 3, 1},
		"version 2":         mutate(func(b []byte) []byte { b[1] = 2; return b }),
		"version 3.5":       mutate(func(b []byte) []byte { b[2] = 5; return b }),
		"empty record":      {0x16, 3, 1, 0, 0},
		"record too long":   {0x16, 3, 1, 0x40, 0x01},
		"server hello":      mutate(func(b []byte) []byte { b[5] = 2; return b }),
		"hello too large":   {0x16, 3, 1, 0x40, 0, 1, 0, 0x40, 0},
		"trailing bytes":    record(handshake(1, append(handshakeOf(t, good)[4:], 0))),
		"bad ext length":    mutate(func(b []byte) []byte { b[len(b)-22] = 0xff; return b }),
		"session id 33":     record(handshake(1, append(append([]byte{3, 3}, make([]byte, 32)...), 33))),
		"odd cipher suites": record(handshake(1, append(append([]byte{3, 3}, make([]byte, 32)...), 0, 0, 3, 1, 2, 3, 1, 0))),
		"no compression":    record(handshake(1, append(append([]byte{3, 3}, make([]byte, 32)...), 0, 0, 2, 1, 2, 0))),
		"short body":        record(handshake(1, []byte{3, 3})),
	} {
		res, done := ParseClientHello(data)
		if !done || res != (Result{}) {
			t.Errorf("%s: %+v, %v; want a final Unknown", name, res, done)
		}
	}
	// A record of another type in the middle of a split ClientHello.
	split := reframe(t, good, 10)
	bad := append(append(append([]byte(nil), split[:15]...), 0x17, 3, 3, 0, 1, 0), split[15:]...)
	if res, done := ParseClientHello(bad); !done || res != (Result{}) {
		t.Errorf("interleaved record: %+v, %v", res, done)
	}
}

// TestNoise: random bytes never panic and never name a flow unless they
// happen to be a ClientHello; most are rejected on the first chunk.
func TestNoise(t *testing.T) {
	rng := rand.New(rand.NewPCG(1, 2))
	buf := make([]byte, 2048)
	for i := range 20000 {
		n := 1 + rng.IntN(len(buf))
		for j := range n {
			buf[j] = byte(rng.Uint32())
		}
		if i%2 == 0 {
			buf[0] = recordTypeHandshake // exercise the TLS path
			buf[1] = 3
		}
		s := New(80)
		cut := rng.IntN(n + 1)
		s.Feed(buf[:cut])
		s.Feed(buf[cut:n])
		if r := s.Result(); r.Host != "" {
			if _, ok := hostName([]byte(r.Host)); !ok {
				t.Fatalf("invalid host %q from noise", r.Host)
			}
		}
	}
}

// TestNotTLSFinalAtOnce: a non-TLS first byte ends sniffing on any port
// other than 80, before any copy.
func TestNotTLSFinalAtOnce(t *testing.T) {
	s := New(22)
	if !s.Feed([]byte("SSH-2.0-OpenSSH_9.9\r\n")) || s.Result() != (Result{}) {
		t.Fatalf("ssh banner: %+v, done %v", s.Result(), s.Done())
	}
	s = New(443)
	if !s.Feed([]byte("GET / HTTP/1.1\r\nHost: www.example.org\r\n\r\n")) || s.Result() != (Result{}) {
		t.Fatalf("http on 443: %+v", s.Result())
	}
	if s.Feed(nil); !s.Done() {
		t.Fatal("not done after an empty chunk")
	}
}

// TestLimit: a ClientHello announced larger than Limit is rejected at
// once; records that never complete one stop at Limit.
func TestLimit(t *testing.T) {
	s := New(443)
	// One maximal record announcing a 16 KiB ClientHello.
	if !s.Feed([]byte{0x16, 3, 1, 0x40, 0, 1, 0, 0x40, 0}) || s.Result() != (Result{}) {
		t.Fatalf("oversized announcement: %+v, done %v", s.Result(), s.Done())
	}
	// A ClientHello cut into 1-byte records, fed one byte at a time: the
	// record headers count, so the outcome is final at Limit bytes.
	ones := make([]int, Limit)
	for i := range ones {
		ones[i] = 1
	}
	stream := reframe(t, buildHello([]ext{sniExt("www.example.org"), {0x1234, make([]byte, 4000)}}), ones...)
	s = New(443)
	fed := 0
	for _, c := range stream {
		fed++
		if s.Feed([]byte{c}) {
			break
		}
	}
	if !s.Done() || fed != Limit || s.Result() != (Result{}) {
		t.Fatalf("done %v after %d bytes: %+v", s.Done(), fed, s.Result())
	}
}

func TestHostName(t *testing.T) {
	for in, want := range map[string]string{
		"Example.ORG":                   "example.org",
		"a-b_c.example.":                "a-b_c.example",
		"xn--bcher-kva.de":              "xn--bcher-kva.de",
		"localhost":                     "localhost",
		"1.2.3.4":                       "",
		"example.123":                   "",
		"":                              "",
		".":                             "",
		".example.org":                  "",
		"example..org":                  "",
		"exa%mple.org":                  "",
		"bücher.de":                     "",
		strings.Repeat("a.", 127) + "a": "",
	} {
		got, ok := hostName([]byte(in))
		if got != want || ok != (want != "") {
			t.Errorf("hostName(%q) = %q, %v; want %q", in, got, ok, want)
		}
	}
}
