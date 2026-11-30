// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

import (
	"strings"
	"testing"
)

func TestHTTPHost(t *testing.T) {
	for _, tc := range []struct {
		name, req string
		want      Result
		done      bool
	}{
		{"get", "GET /a/b?c=d HTTP/1.1\r\nHost: www.Example.org\r\nAccept: */*\r\n\r\n", Result{Proto: HTTP, Host: "www.example.org"}, true},
		{"port", "POST /x HTTP/1.1\r\nUser-Agent: t\r\nhost:example.org:8080 \r\n\r\nbody", Result{Proto: HTTP, Host: "example.org"}, true},
		{"lf only", "HEAD / HTTP/1.0\nHOST:\texample.net\n\n", Result{Proto: HTTP, Host: "example.net"}, true},
		{"host line before the end", "GET / HTTP/1.1\r\nHost: example.org\r\nCookie: sec", Result{Proto: HTTP, Host: "example.org"}, true},
		{"no host", "GET / HTTP/1.0\r\nAccept: */*\r\n\r\n", Result{Proto: HTTP}, true},
		{"ipv4 host", "GET / HTTP/1.1\r\nHost: 192.0.2.1:80\r\n\r\n", Result{Proto: HTTP}, true},
		{"ipv6 host", "GET / HTTP/1.1\r\nHost: [2001:db8::1]:80\r\n\r\n", Result{Proto: HTTP}, true},
		{"bad port", "GET / HTTP/1.1\r\nHost: example.org:http\r\n\r\n", Result{Proto: HTTP}, true},
		{"empty host", "GET / HTTP/1.1\r\nHost:\r\n\r\n", Result{Proto: HTTP}, true},
		{"space before colon", "GET / HTTP/1.1\r\nHost : example.org\r\n\r\n", Result{Proto: HTTP}, true},
		{"http2 preface", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", Result{}, true},
		{"lower-case method", "get / HTTP/1.1\r\nHost: example.org\r\n\r\n", Result{}, true},
		{"no version", "GET /\r\nHost: example.org\r\n\r\n", Result{}, true},
		{"empty target", "GET  HTTP/1.1\r\n", Result{}, true},
		{"binary", "\x00\x01\x02\x03", Result{}, true},
		{"banner reply", "220 smtp.example.org ESMTP\r\n", Result{}, true},
		{"incomplete line", "GET /long/path", Result{}, false},
		{"incomplete headers", "GET / HTTP/1.1\r\nAccept: */*\r\n", Result{}, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			res, done := ParseHTTPHost([]byte(tc.req))
			if res != tc.want || done != tc.done {
				t.Fatalf("got %+v, %v; want %+v, %v", res, done, tc.want, tc.done)
			}
			// The same through a Sniffer on port 80, split at every offset.
			for i := 0; i <= len(tc.req); i++ {
				res, done := feedChunks(80, []byte(tc.req), i)
				if res != tc.want || done != tc.done {
					t.Fatalf("cut at %d: %+v, %v", i, res, done)
				}
			}
		})
	}
}

// TestHTTPLimit: the Host header only counts within the first HTTPLimit
// bytes, whatever the chunking.
func TestHTTPLimit(t *testing.T) {
	pad := "X-Pad: " + strings.Repeat("p", HTTPLimit) + "\r\n"
	req := "GET / HTTP/1.1\r\n" + pad + "Host: example.org\r\n\r\n"
	for _, cut := range []int{0, 10, HTTPLimit - 1, HTTPLimit, HTTPLimit + 1} {
		res, done := feedChunks(80, []byte(req), cut)
		if !done || res != (Result{}) {
			t.Fatalf("cut at %d: %+v, %v", cut, res, done)
		}
	}
	// Exactly at the limit the Host line still counts.
	head := "GET / HTTP/1.1\r\n"
	fill := "X-Pad: " + strings.Repeat("p", HTTPLimit-len(head)-len("X-Pad: \r\nHost: a.example\n")) + "\r\n"
	req = head + fill + "Host: a.example\n"
	if len(req) != HTTPLimit {
		t.Fatalf("request of %d bytes", len(req))
	}
	if res, done := feedChunks(80, []byte(req+"\r\n"), 100, 2000); !done || res.Host != "a.example" {
		t.Fatalf("host at the limit: %+v, %v", res, done)
	}
}

// TestTLSOnPort80: a ClientHello on port 80 is parsed as TLS.
func TestTLSOnPort80(t *testing.T) {
	res, done := feedChunks(80, buildHello([]ext{sniExt("www.example.org")}), 7)
	if !done || res != (Result{Proto: TLS, Host: "www.example.org"}) {
		t.Fatalf("got %+v, %v", res, done)
	}
}
