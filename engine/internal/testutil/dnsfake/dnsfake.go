// SPDX-License-Identifier: GPL-3.0-or-later

// Package dnsfake is a DNS server on loopback for the tests of the fake DNS
// relay: it answers over UDP and TCP (RFC 7766 framing) on the same port
// with a handler, and records the queries it receives. It also builds
// messages and ECH configurations. Test-only: never import it from
// production code.
package dnsfake

import (
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"

	"golang.org/x/net/dns/dnsmessage"
)

// Handler returns the response to query, or nil to stay silent.
type Handler func(query []byte) []byte

// Server is a DNS server on 127.0.0.1.
type Server struct {
	udp *net.UDPConn
	tcp *net.TCPListener
	h   Handler
	wg  sync.WaitGroup

	mu      sync.Mutex
	queries [][]byte
	tcpN    int
	conns   map[net.Conn]struct{}
}

// Start starts a server answering with h on a random port, UDP and TCP.
func Start(h Handler) (*Server, error) {
	for range 20 {
		u, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			return nil, err
		}
		port := u.LocalAddr().(*net.UDPAddr).Port
		t, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port})
		if err != nil {
			_ = u.Close()
			continue // the TCP port is taken: try another one
		}
		s := &Server{udp: u, tcp: t, h: h, conns: map[net.Conn]struct{}{}}
		s.wg.Add(2)
		go s.serveUDP()
		go s.serveTCP()
		return s, nil
	}
	return nil, errors.New("dnsfake: no free port")
}

// Port returns the port of the server (UDP and TCP).
func (s *Server) Port() uint16 { return s.udp.LocalAddr().(*net.UDPAddr).AddrPort().Port() }

// AddrPort returns the address of the server.
func (s *Server) AddrPort() netip.AddrPort {
	return netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), s.Port())
}

// Queries returns a copy of the queries received, in order.
func (s *Server) Queries() [][]byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([][]byte, len(s.queries))
	copy(out, s.queries)
	return out
}

// TCPConns returns the number of TCP connections accepted.
func (s *Server) TCPConns() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.tcpN
}

func (s *Server) record(q []byte) []byte {
	q = append([]byte(nil), q...)
	s.mu.Lock()
	s.queries = append(s.queries, q)
	s.mu.Unlock()
	if s.h == nil {
		return nil
	}
	return s.h(q)
}

func (s *Server) serveUDP() {
	defer s.wg.Done()
	buf := make([]byte, 65535)
	for {
		n, addr, err := s.udp.ReadFromUDPAddrPort(buf)
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if resp := s.record(buf[:n]); resp != nil {
			_, _ = s.udp.WriteToUDPAddrPort(resp, addr)
		}
	}
}

func (s *Server) serveTCP() {
	defer s.wg.Done()
	for {
		c, err := s.tcp.Accept()
		if err != nil {
			return
		}
		s.mu.Lock()
		s.tcpN++
		s.conns[c] = struct{}{}
		s.mu.Unlock()
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer func() {
				_ = c.Close()
				s.mu.Lock()
				delete(s.conns, c)
				s.mu.Unlock()
			}()
			for {
				var l [2]byte
				if _, err := io.ReadFull(c, l[:]); err != nil {
					return
				}
				q := make([]byte, binary.BigEndian.Uint16(l[:]))
				if _, err := io.ReadFull(c, q); err != nil {
					return
				}
				resp := s.record(q)
				if resp == nil {
					continue
				}
				out := binary.BigEndian.AppendUint16(nil, uint16(len(resp)))
				if _, err := c.Write(append(out, resp...)); err != nil {
					return
				}
			}
		}()
	}
}

// Close stops the server and waits for its goroutines.
func (s *Server) Close() {
	_ = s.udp.Close()
	_ = s.tcp.Close()
	s.mu.Lock()
	for c := range s.conns {
		_ = c.Close()
	}
	s.mu.Unlock()
	s.wg.Wait()
}

// Query builds a query for name and type with id, RD set.
func Query(id uint16, name string, typ dnsmessage.Type) []byte {
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: id, RecursionDesired: true})
	_ = b.StartQuestions()
	_ = b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName(name), Type: typ, Class: dnsmessage.ClassINET})
	msg, err := b.Finish()
	if err != nil {
		panic(err)
	}
	return msg
}

// Reply builds the response to query with the given answers and
// additional records (either may be nil). It panics on a malformed query.
func Reply(query []byte, answers, additionals []dnsmessage.Resource) []byte {
	var p dnsmessage.Parser
	h, err := p.Start(query)
	if err != nil {
		panic(err)
	}
	qs, err := p.AllQuestions()
	if err != nil {
		panic(err)
	}
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: h.ID, Response: true, RecursionDesired: h.RecursionDesired, RecursionAvailable: true})
	b.EnableCompression()
	_ = b.StartQuestions()
	for _, q := range qs {
		_ = b.Question(q)
	}
	_ = b.StartAnswers()
	for _, r := range answers {
		if err := addResource(&b, r); err != nil {
			panic(err)
		}
	}
	_ = b.StartAdditionals()
	for _, r := range additionals {
		if err := addResource(&b, r); err != nil {
			panic(err)
		}
	}
	msg, err := b.Finish()
	if err != nil {
		panic(err)
	}
	return msg
}

func addResource(b *dnsmessage.Builder, r dnsmessage.Resource) error {
	switch body := r.Body.(type) {
	case *dnsmessage.AResource:
		return b.AResource(r.Header, *body)
	case *dnsmessage.AAAAResource:
		return b.AAAAResource(r.Header, *body)
	case *dnsmessage.HTTPSResource:
		return b.HTTPSResource(r.Header, *body)
	case *dnsmessage.SVCBResource:
		return b.SVCBResource(r.Header, *body)
	case *dnsmessage.CNAMEResource:
		return b.CNAMEResource(r.Header, *body)
	case *dnsmessage.UnknownResource:
		return b.UnknownResource(r.Header, *body)
	}
	return errors.New("dnsfake: unsupported resource")
}

// HTTPS returns an HTTPS record for name (ServiceMode, target ".") with
// the given ECHConfigList in the "ech" parameter (none if nil).
func HTTPS(name string, ttl uint32, echList []byte) dnsmessage.Resource {
	r := dnsmessage.HTTPSResource{SVCBResource: dnsmessage.SVCBResource{Priority: 1, Target: dnsmessage.MustNewName(".")}}
	r.SetParam(dnsmessage.SVCParamALPN, []byte("\x02h2"))
	if echList != nil {
		r.SetParam(dnsmessage.SVCParamECH, echList)
	}
	return dnsmessage.Resource{
		Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name), Class: dnsmessage.ClassINET, TTL: ttl},
		Body:   &r,
	}
}

// SVCB is HTTPS for an SVCB record.
func SVCB(name string, ttl uint32, echList []byte) dnsmessage.Resource {
	r := HTTPS(name, ttl, echList)
	r.Body = &r.Body.(*dnsmessage.HTTPSResource).SVCBResource
	return r
}

// A returns an A record.
func A(name string, ttl uint32, a netip.Addr) dnsmessage.Resource {
	return dnsmessage.Resource{
		Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name), Class: dnsmessage.ClassINET, TTL: ttl},
		Body:   &dnsmessage.AResource{A: a.As4()},
	}
}

// AAAA returns an AAAA record.
func AAAA(name string, ttl uint32, a netip.Addr) dnsmessage.Resource {
	return dnsmessage.Resource{
		Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name), Class: dnsmessage.ClassINET, TTL: ttl},
		Body:   &dnsmessage.AAAAResource{AAAA: a.As16()},
	}
}

// CNAME returns a CNAME record from name to target.
func CNAME(name string, ttl uint32, target string) dnsmessage.Resource {
	return dnsmessage.Resource{
		Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(name), Class: dnsmessage.ClassINET, TTL: ttl},
		Body:   &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName(target)},
	}
}

// WithRCode returns a copy of msg (at least 4 bytes) with the response
// code rcode (0 to 15).
func WithRCode(msg []byte, rcode int) []byte {
	out := append([]byte(nil), msg...)
	out[3] = out[3]&0xf0 | byte(rcode&0x0f)
	return out
}

// WithTC returns a copy of msg (at least 4 bytes) with the TC bit set.
func WithTC(msg []byte) []byte {
	out := append([]byte(nil), msg...)
	out[2] |= 0x02
	return out
}

// ECHVersion is the ECHConfig version of RFC 9849.
const ECHVersion = 0xfe0d

// ECHConfig builds one ECHConfig (RFC 9849, section 4) of version with an
// X25519 public key pub (32 bytes), HKDF-SHA256/AES-128-GCM and publicName.
func ECHConfig(version uint16, pub []byte, publicName string) []byte {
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
	cfg := binary.BigEndian.AppendUint16(nil, version)
	cfg = binary.BigEndian.AppendUint16(cfg, uint16(len(c)))
	return append(cfg, c...)
}

// ECHConfigList joins configs into an ECHConfigList.
func ECHConfigList(configs ...[]byte) []byte {
	var body []byte
	for _, c := range configs {
		body = append(body, c...)
	}
	return append(binary.BigEndian.AppendUint16(nil, uint16(len(body))), body...)
}
