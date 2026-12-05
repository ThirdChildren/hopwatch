// SPDX-License-Identifier: GPL-3.0-or-later

// Package dotfake is a DNS over TLS server on loopback for the tests of
// the DoT forwarder (RFC 7858 framing over TLS), with a test CA to issue
// its certificates. Every query is handled on its own goroutine and its
// response written as soon as it is ready, so responses may come out of
// order. Test-only: never import it from production code.
package dotfake

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"io"
	"math/big"
	"net"
	"net/netip"
	"sync"
	"time"
)

// CA is a test certification authority.
type CA struct {
	Cert *x509.Certificate
	key  *ecdsa.PrivateKey
}

// NewCA returns a new CA named name.
func NewCA(name string) (*CA, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: name},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	return &CA{Cert: cert, key: key}, nil
}

// Leaf issues a server certificate for the DNS name, valid between
// notBefore and notAfter.
func (ca *CA) Leaf(name string, notBefore, notAfter time.Time) (tls.Certificate, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, err
	}
	serial, err := rand.Int(rand.Reader, big.NewInt(1<<62))
	if err != nil {
		return tls.Certificate{}, err
	}
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: name},
		DNSNames:     []string{name},
		NotBefore:    notBefore,
		NotAfter:     notAfter,
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca.Cert, &key.PublicKey, ca.key)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
}

// ValidLeaf issues a certificate for name valid from an hour ago to a day
// from now.
func (ca *CA) ValidLeaf(name string) (tls.Certificate, error) {
	return ca.Leaf(name, time.Now().Add(-time.Hour), time.Now().Add(24*time.Hour))
}

// Handler returns the response to query, or nil to stay silent. It runs
// on its own goroutine per query and may block.
type Handler func(query []byte) []byte

// Server is a DoT server on 127.0.0.1.
type Server struct {
	ln  net.Listener
	cfg *tls.Config
	h   Handler
	wg  sync.WaitGroup

	mu         sync.Mutex
	queries    [][]byte
	accepted   int
	handshakes int
	resumed    int
	open       map[net.Conn]struct{}
	closed     bool
}

// Start starts a server presenting cert and answering with h.
func Start(cert tls.Certificate, h Handler) (*Server, error) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	s := &Server{
		ln:   ln,
		cfg:  &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12},
		h:    h,
		open: map[net.Conn]struct{}{},
	}
	s.wg.Add(1)
	go s.serve()
	return s, nil
}

// AddrPort returns the address of the server.
func (s *Server) AddrPort() netip.AddrPort {
	return s.ln.Addr().(*net.TCPAddr).AddrPort()
}

// Queries returns a copy of the queries received, in order of arrival.
func (s *Server) Queries() [][]byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([][]byte, len(s.queries))
	copy(out, s.queries)
	return out
}

// Stats returns the TCP connections accepted, the TLS handshakes completed
// (resumed ones included), the resumed handshakes and the connections
// open now.
func (s *Server) Stats() (accepted, handshakes, resumed, open int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.accepted, s.handshakes, s.resumed, len(s.open)
}

func (s *Server) serve() {
	defer s.wg.Done()
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return
		}
		s.mu.Lock()
		if s.closed {
			s.mu.Unlock()
			_ = c.Close()
			return
		}
		s.accepted++
		s.open[c] = struct{}{}
		s.mu.Unlock()
		s.wg.Add(1)
		go s.handle(c)
	}
}

func (s *Server) handle(raw net.Conn) {
	defer s.wg.Done()
	var qwg sync.WaitGroup
	defer func() {
		_ = raw.Close()
		qwg.Wait()
		s.mu.Lock()
		delete(s.open, raw)
		s.mu.Unlock()
	}()
	tc := tls.Server(raw, s.cfg)
	_ = tc.SetDeadline(time.Now().Add(10 * time.Second))
	if err := tc.Handshake(); err != nil {
		return
	}
	_ = tc.SetDeadline(time.Time{})
	s.mu.Lock()
	s.handshakes++
	if tc.ConnectionState().DidResume {
		s.resumed++
	}
	s.mu.Unlock()
	var wmu sync.Mutex
	for {
		var l [2]byte
		if _, err := io.ReadFull(tc, l[:]); err != nil {
			return
		}
		q := make([]byte, binary.BigEndian.Uint16(l[:]))
		if _, err := io.ReadFull(tc, q); err != nil {
			return
		}
		s.mu.Lock()
		s.queries = append(s.queries, append([]byte(nil), q...))
		s.mu.Unlock()
		if s.h == nil {
			continue
		}
		qwg.Add(1)
		go func() {
			defer qwg.Done()
			resp := s.h(q)
			if resp == nil {
				return
			}
			out := binary.BigEndian.AppendUint16(nil, uint16(len(resp)))
			wmu.Lock()
			defer wmu.Unlock()
			_, _ = tc.Write(append(out, resp...))
		}()
	}
}

// CloseConns closes the open connections (as a server closing idle
// connections would) and keeps listening.
func (s *Server) CloseConns() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for c := range s.open {
		_ = c.Close()
	}
}

// Close stops the server and waits for its goroutines. Handlers blocked
// forever keep it waiting: unblock them first.
func (s *Server) Close() {
	s.mu.Lock()
	s.closed = true
	for c := range s.open {
		_ = c.Close()
	}
	s.mu.Unlock()
	_ = s.ln.Close()
	s.wg.Wait()
}

// Blackhole is a TCP listener that accepts connections and never answers
// (a resolver that does not complete the TLS handshake).
type Blackhole struct {
	ln net.Listener
	wg sync.WaitGroup

	mu    sync.Mutex
	conns []net.Conn
}

// StartBlackhole starts a Blackhole on 127.0.0.1.
func StartBlackhole() (*Blackhole, error) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	b := &Blackhole{ln: ln}
	b.wg.Add(1)
	go func() {
		defer b.wg.Done()
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			b.mu.Lock()
			b.conns = append(b.conns, c)
			b.mu.Unlock()
		}
	}()
	return b, nil
}

// AddrPort returns the address of the listener.
func (b *Blackhole) AddrPort() netip.AddrPort { return b.ln.Addr().(*net.TCPAddr).AddrPort() }

// Accepted returns the connections accepted.
func (b *Blackhole) Accepted() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return len(b.conns)
}

// Close stops the listener and closes its connections.
func (b *Blackhole) Close() {
	_ = b.ln.Close()
	b.wg.Wait()
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, c := range b.conns {
		_ = c.Close()
	}
}
