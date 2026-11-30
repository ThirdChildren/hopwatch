// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

import (
	"crypto/tls"
	"testing"
)

// BenchmarkParseClientHello: a typical TLS 1.3 ClientHello (with the
// post-quantum key share) in one chunk, parsed in place.
func BenchmarkParseClientHello(b *testing.B) {
	hello := clientHello(b, &tls.Config{ServerName: "www.example.org", NextProtos: []string{"h2", "http/1.1"}})
	b.SetBytes(int64(len(hello)))
	b.ReportAllocs()
	for b.Loop() {
		s := New(443)
		if !s.Feed(hello) {
			b.Fatal("not final")
		}
	}
}

// BenchmarkSnifferSplit: a large ClientHello in three chunks (copy path).
func BenchmarkSnifferSplit(b *testing.B) {
	hello := clientHello(b, &tls.Config{ServerName: "big.example.org", NextProtos: bigALPN()})
	c1, c2 := len(hello)/3, 2*len(hello)/3
	b.SetBytes(int64(len(hello)))
	b.ReportAllocs()
	for b.Loop() {
		s := New(443)
		s.Feed(hello[:c1])
		s.Feed(hello[c1:c2])
		if !s.Feed(hello[c2:]) {
			b.Fatal("not final")
		}
	}
}

// BenchmarkParseHTTPHost: a typical request head in one chunk.
func BenchmarkParseHTTPHost(b *testing.B) {
	req := []byte("GET /index.html HTTP/1.1\r\nUser-Agent: Mozilla/5.0 (Linux; Android 16)\r\n" +
		"Accept: */*\r\nAccept-Encoding: gzip\r\nHost: www.example.org\r\nConnection: keep-alive\r\n\r\n")
	b.SetBytes(int64(len(req)))
	b.ReportAllocs()
	for b.Loop() {
		s := New(80)
		if !s.Feed(req) {
			b.Fatal("not final")
		}
	}
}

// BenchmarkNotTLS: the cost on a flow that is neither TLS nor HTTP.
func BenchmarkNotTLS(b *testing.B) {
	p := []byte("SSH-2.0-OpenSSH_9.9\r\n")
	b.ReportAllocs()
	for b.Loop() {
		s := New(22)
		s.Feed(p)
	}
}
