// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

// captureConn records what a TLS client writes and makes every read fail,
// so a handshake stops right after the ClientHello. Nothing touches the
// network.
type captureConn struct{ buf bytes.Buffer }

func (c *captureConn) Read([]byte) (int, error)         { return 0, io.EOF }
func (c *captureConn) Write(p []byte) (int, error)      { return c.buf.Write(p) }
func (c *captureConn) Close() error                     { return nil }
func (c *captureConn) LocalAddr() net.Addr              { return &net.TCPAddr{} }
func (c *captureConn) RemoteAddr() net.Addr             { return &net.TCPAddr{} }
func (c *captureConn) SetDeadline(time.Time) error      { return nil }
func (c *captureConn) SetReadDeadline(time.Time) error  { return nil }
func (c *captureConn) SetWriteDeadline(time.Time) error { return nil }

// clientHello returns the bytes a crypto/tls client sends first with cfg.
func clientHello(t testing.TB, cfg *tls.Config) []byte {
	t.Helper()
	c := &captureConn{}
	if err := tls.Client(c, cfg).Handshake(); err == nil {
		t.Fatal("handshake without a server succeeded")
	}
	if c.buf.Len() == 0 {
		t.Fatal("no ClientHello written")
	}
	return c.buf.Bytes()
}

// bigALPN is a long ALPN list (first value "h2") that makes the ClientHello
// span several TCP segments.
func bigALPN() []string {
	protos := []string{"h2", "http/1.1"}
	for i := range 24 {
		protos = append(protos, strings.Repeat(string(rune('a'+i)), 200))
	}
	return protos
}

// echConfigList builds an ECHConfigList (RFC 9849, section 4) for a fresh
// X25519 key with publicName as the public name.
func echConfigList(t testing.TB, publicName string) []byte {
	t.Helper()
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pub := key.PublicKey().Bytes()
	var c []byte
	c = append(c, 7)                                       // config_id
	c = binary.BigEndian.AppendUint16(c, 0x0020)           // DHKEM(X25519, HKDF-SHA256)
	c = binary.BigEndian.AppendUint16(c, uint16(len(pub))) // public_key
	c = append(c, pub...)
	c = binary.BigEndian.AppendUint16(c, 4)      // cipher_suites
	c = binary.BigEndian.AppendUint16(c, 0x0001) // HKDF-SHA256
	c = binary.BigEndian.AppendUint16(c, 0x0001) // AES-128-GCM
	c = append(c, 0)                             // maximum_name_length
	c = append(c, byte(len(publicName)))
	c = append(c, publicName...)
	c = binary.BigEndian.AppendUint16(c, 0) // extensions
	var cfg []byte
	cfg = binary.BigEndian.AppendUint16(cfg, extECH)
	cfg = binary.BigEndian.AppendUint16(cfg, uint16(len(c)))
	cfg = append(cfg, c...)
	return append(binary.BigEndian.AppendUint16(nil, uint16(len(cfg))), cfg...)
}

// handshakeOf returns the handshake message carried by the records of a
// ClientHello (the record headers removed).
func handshakeOf(t testing.TB, records []byte) []byte {
	t.Helper()
	var hs []byte
	for p := records; len(p) > 0; {
		if len(p) < recordHeaderLen {
			t.Fatal("truncated record header")
		}
		n := int(binary.BigEndian.Uint16(p[3:5]))
		hs = append(hs, p[recordHeaderLen:recordHeaderLen+n]...)
		p = p[recordHeaderLen+n:]
	}
	return hs
}

// reframe splits the handshake message of hello into TLS records with the
// given payload sizes (the last record takes the rest).
func reframe(t testing.TB, hello []byte, sizes ...int) []byte {
	t.Helper()
	hs := handshakeOf(t, hello)
	var out []byte
	for i := 0; len(hs) > 0; i++ {
		n := len(hs)
		if i < len(sizes) && sizes[i] < n {
			n = sizes[i]
		}
		out = append(out, recordTypeHandshake, 3, 1)
		out = binary.BigEndian.AppendUint16(out, uint16(n))
		out = append(out, hs[:n]...)
		hs = hs[n:]
	}
	return out
}

// ext is a raw TLS extension for synthetic ClientHellos.
type ext struct {
	typ  uint16
	data []byte
}

// buildHello builds a synthetic ClientHello record with the given
// extensions (nil: no extensions block at all).
func buildHello(exts []ext) []byte {
	var body []byte
	body = append(body, 3, 3)                // legacy_version
	body = append(body, make([]byte, 32)...) // random
	body = append(body, 0)                   // session id
	body = append(body, 0, 2, 0x13, 0x01)    // cipher suites
	body = append(body, 1, 0)                // compression
	if exts != nil {
		var eb []byte
		for _, e := range exts {
			eb = binary.BigEndian.AppendUint16(eb, e.typ)
			eb = binary.BigEndian.AppendUint16(eb, uint16(len(e.data)))
			eb = append(eb, e.data...)
		}
		body = binary.BigEndian.AppendUint16(body, uint16(len(eb)))
		body = append(body, eb...)
	}
	return record(handshake(handshakeTypeClientHello, body))
}

func handshake(typ byte, body []byte) []byte {
	n := len(body)
	return append([]byte{typ, byte(n >> 16), byte(n >> 8), byte(n)}, body...)
}

func record(payload []byte) []byte {
	out := []byte{recordTypeHandshake, 3, 1}
	out = binary.BigEndian.AppendUint16(out, uint16(len(payload)))
	return append(out, payload...)
}

// sniExt is a server_name extension with one host_name.
func sniExt(name string) ext {
	var d []byte
	d = binary.BigEndian.AppendUint16(d, uint16(3+len(name)))
	d = append(d, sniHostName)
	d = binary.BigEndian.AppendUint16(d, uint16(len(name)))
	return ext{extServerName, append(d, name...)}
}

// alpnExt is an ALPN extension with the given protocols.
func alpnExt(protos ...string) ext {
	var l []byte
	for _, p := range protos {
		l = append(l, byte(len(p)))
		l = append(l, p...)
	}
	return ext{extALPN, append(binary.BigEndian.AppendUint16(nil, uint16(len(l))), l...)}
}

// echExt is an outer ECH extension with a random-looking payload, as a
// GREASE ECH (RFC 9849, section 6.2) or a real one look on the wire.
func echExt() ext {
	d := []byte{0, 0, 1, 0, 1, 42} // outer, HKDF-SHA256, AES-128-GCM, config_id
	d = binary.BigEndian.AppendUint16(d, 32)
	d = append(d, bytes.Repeat([]byte{0xa5}, 32)...)
	d = binary.BigEndian.AppendUint16(d, 200)
	d = append(d, bytes.Repeat([]byte{0x5a}, 200)...)
	return ext{extECH, d}
}

// feedChunks feeds data to a fresh Sniffer for port in chunks cut at the
// given offsets and returns the outcome and whether it was final.
func feedChunks(port uint16, data []byte, cuts ...int) (Result, bool) {
	s := New(port)
	prev := 0
	for _, c := range append(cuts, len(data)) {
		if s.Feed(data[prev:c]) {
			break
		}
		prev = c
	}
	return s.Result(), s.Done()
}
