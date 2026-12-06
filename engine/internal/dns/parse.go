// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"net/netip"
	"strconv"

	"golang.org/x/net/dns/dnsmessage"
)

// maxCacheAddrs bounds the addresses of one message added to the IP->name
// cache.
const maxCacheAddrs = 32

// summary is what the engine keeps of a DNS response (parseMessage).
type summary struct {
	rcode     int
	truncated bool
	// hasQuestion: the first question parsed; qname (display form: lower
	// case, no trailing dot) and qtype are set.
	hasQuestion bool
	qname       string
	qtype       dnsmessage.Type
	// answers are the addresses and CNAME targets of the answer section,
	// at most MaxEventAnswers.
	answers []string
	// ttl is the smallest TTL of the answer section (hasTTL: not empty).
	ttl    uint32
	hasTTL bool
	// addrs are the A and AAAA records of the answer section, at most
	// maxCacheAddrs.
	addrs []addrTTL
	// ech are the ECH public names of the HTTPS and SVCB records of the
	// answer and additional sections, at most maxNamesPerMessage.
	ech []nameTTL
}

type addrTTL struct {
	a   netip.Addr
	ttl uint32
}

type nameTTL struct {
	name string
	ttl  uint32
}

// parseMessage reads msg into s. It returns false if not even the header
// parses. Records that do not parse are skipped; a section that does not
// parse ends the analysis (what was read so far is kept). The HTTPS and
// SVCB records are read in the answer and additional sections (ADR-072),
// the addresses and CNAME targets in the answer section only. An ECH
// public name equal to the name asked is not kept: that name fronts for
// itself, it hides no other destination (finding 44 of docs/plans/M1.md
// §13, ADR-081). A public name equal only to the owner of its record is
// kept: in a CNAME chain (www.example.com -> example.com) the owner is
// not the destination, and example.com does front for www.example.com.
func parseMessage(msg []byte, s *summary) bool {
	var p dnsmessage.Parser
	h, err := p.Start(msg)
	if err != nil {
		return false
	}
	s.rcode = int(h.RCode)
	s.truncated = h.Truncated
	q, err := p.Question()
	switch err {
	case nil:
		s.hasQuestion, s.qname, s.qtype = true, displayName(q.Name), q.Type
		if p.SkipAllQuestions() != nil {
			return true
		}
	case dnsmessage.ErrSectionDone:
	default:
		return true
	}
	emit := func(h dnsmessage.ResourceHeader, r dnsmessage.SVCBResource) {
		v, ok := r.GetParam(dnsmessage.SVCParamECH)
		if !ok {
			return
		}
		ParseECHConfigList(v, func(name string) {
			if len(s.ech) < maxNamesPerMessage && name != s.qname {
				s.ech = append(s.ech, nameTTL{name, h.TTL})
			}
		})
	}
	for {
		rh, err := p.AnswerHeader()
		if err == dnsmessage.ErrSectionDone {
			break
		}
		if err != nil {
			return true
		}
		if !s.hasTTL || rh.TTL < s.ttl {
			s.ttl, s.hasTTL = rh.TTL, true
		}
		if !s.answer(&p, rh, emit) && p.SkipAnswer() != nil {
			return true
		}
	}
	if p.SkipAllAuthorities() != nil {
		return true
	}
	for {
		rh, err := p.AdditionalHeader()
		if err != nil {
			return true
		}
		if !svcbRecord(&p, rh, emit) && p.SkipAdditional() != nil {
			return true
		}
	}
}

// answer parses the body of an answer record of interest. It returns
// false if the body was not consumed (another type, or a malformed
// record): the caller skips it.
func (s *summary) answer(p *dnsmessage.Parser, h dnsmessage.ResourceHeader, emit func(dnsmessage.ResourceHeader, dnsmessage.SVCBResource)) bool {
	switch h.Type {
	case dnsmessage.TypeA:
		r, err := p.AResource()
		if err != nil {
			return false
		}
		s.addAddr(netip.AddrFrom4(r.A), h.TTL)
		return true
	case dnsmessage.TypeAAAA:
		r, err := p.AAAAResource()
		if err != nil {
			return false
		}
		s.addAddr(netip.AddrFrom16(r.AAAA), h.TTL)
		return true
	case dnsmessage.TypeCNAME:
		r, err := p.CNAMEResource()
		if err != nil {
			return false
		}
		if len(s.answers) < MaxEventAnswers {
			s.answers = append(s.answers, displayName(r.CNAME))
		}
		return true
	}
	return svcbRecord(p, h, emit)
}

func (s *summary) addAddr(a netip.Addr, ttl uint32) {
	if len(s.answers) < MaxEventAnswers {
		s.answers = append(s.answers, a.String())
	}
	if len(s.addrs) < maxCacheAddrs {
		s.addrs = append(s.addrs, addrTTL{a, ttl})
	}
}

// svcbRecord parses the body of the record whose header is h if it is an
// HTTPS or SVCB record, and passes it to emit. It returns false if the
// body was not consumed (another type, or a malformed record): the caller
// skips it.
func svcbRecord(p *dnsmessage.Parser, h dnsmessage.ResourceHeader, emit func(dnsmessage.ResourceHeader, dnsmessage.SVCBResource)) bool {
	switch h.Type {
	case dnsmessage.TypeHTTPS:
		r, err := p.HTTPSResource()
		if err != nil {
			return false
		}
		emit(h, r.SVCBResource)
		return true
	case dnsmessage.TypeSVCB:
		r, err := p.SVCBResource()
		if err != nil {
			return false
		}
		emit(h, r)
		return true
	}
	return false
}

// scanECHNames calls fn with every ECH public name kept by parseMessage
// from resp, with the TTL of its record, at most maxNamesPerMessage names.
func scanECHNames(resp []byte, fn func(name string, ttl uint32)) {
	var s summary
	parseMessage(resp, &s)
	for _, n := range s.ech {
		fn(n.name, n.ttl)
	}
}

// queryQuestion returns the first question of a query, or false if the
// query has none or it does not parse (Stats.dnsMalformed).
func queryQuestion(q []byte) (name string, typ dnsmessage.Type, ok bool) {
	var p dnsmessage.Parser
	if _, err := p.Start(q); err != nil {
		return "", 0, false
	}
	qq, err := p.Question()
	if err != nil {
		return "", 0, false
	}
	return displayName(qq.Name), qq.Type, true
}

// isTruncated reports whether msg (at least headerLen bytes) has the TC
// bit set.
func isTruncated(msg []byte) bool {
	return len(msg) >= headerLen && msg[2]&0x02 != 0
}

// displayName returns n in lower case (ASCII) without the trailing dot;
// the root is "". The bytes are kept as they are otherwise: the events
// escape them, and only names that pass sniff.HostName become flow names.
func displayName(n dnsmessage.Name) string {
	d := n.Data[:min(int(n.Length), len(n.Data))]
	if k := len(d); k > 0 && d[k-1] == '.' {
		d = d[:k-1]
	}
	b := make([]byte, len(d))
	for i, c := range d {
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		b[i] = c
	}
	return string(b)
}

// typeNames are the mnemonics of the types reported in the events.
var typeNames = map[dnsmessage.Type]string{
	dnsmessage.TypeA: "A", dnsmessage.TypeNS: "NS", dnsmessage.TypeCNAME: "CNAME",
	dnsmessage.TypeSOA: "SOA", dnsmessage.TypePTR: "PTR", dnsmessage.TypeMX: "MX",
	dnsmessage.TypeTXT: "TXT", dnsmessage.TypeAAAA: "AAAA", dnsmessage.TypeSRV: "SRV",
	dnsmessage.TypeOPT: "OPT", dnsmessage.TypeSVCB: "SVCB", dnsmessage.TypeHTTPS: "HTTPS",
	dnsmessage.TypeWKS: "WKS", dnsmessage.TypeHINFO: "HINFO", dnsmessage.TypeMINFO: "MINFO",
	dnsmessage.TypeAXFR: "AXFR", dnsmessage.TypeALL: "ANY",
	35: "NAPTR", 43: "DS", 46: "RRSIG", 47: "NSEC", 48: "DNSKEY", 52: "TLSA", 257: "CAA",
}

// typeName returns the mnemonic of t, or "TYPE<n>" (RFC 3597).
func typeName(t dnsmessage.Type) string {
	if s, ok := typeNames[t]; ok {
		return s
	}
	return "TYPE" + strconv.Itoa(int(t))
}
