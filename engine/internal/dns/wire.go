// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"encoding/binary"

	"golang.org/x/net/dns/dnsmessage"
)

// Low-level helpers on DNS messages in wire format, used by the DoT
// forwarder (ADR-051): EDNS(0) padding of the queries (RFC 8467), the UDP
// size limit of a query and the truncation of a response that does not
// fit it, the rcodes that make the forwarders try the next server. They
// never trust the counts of the header: every offset is checked.

const (
	typeOPT  = 41  // EDNS(0) pseudo-record (RFC 6891)
	typeTSIG = 250 // transaction signature: must stay the last record
	// optPadding is the EDNS(0) Padding option code (RFC 7830).
	optPadding = 12
	// PaddingBlock is the block size of the padded queries (RFC 8467,
	// section 4.1, "Block-Length Padding": 128 octets for queries).
	PaddingBlock = 128
	// minUDPPayload is the UDP size limit of a query without OPT (RFC
	// 1035 section 2.3.4), and the floor of the advertised size (RFC 6891
	// section 6.2.5).
	minUDPPayload = 512
	// maxNameSteps bounds the labels walked in one name.
	maxNameSteps = 128
)

// skipName returns the offset after the name starting at off in msg. A
// compression pointer ends the name (it is not followed).
func skipName(msg []byte, off int) (int, bool) {
	for range maxNameSteps {
		if off >= len(msg) {
			return 0, false
		}
		l := int(msg[off])
		switch {
		case l == 0:
			return off + 1, true
		case l&0xc0 == 0xc0:
			if off+2 > len(msg) {
				return 0, false
			}
			return off + 2, true
		case l&0xc0 != 0:
			return 0, false // reserved label types
		}
		off += 1 + l
	}
	return 0, false
}

// rr locates one resource record of a message.
type rr struct {
	typ    uint16 // record type
	class  uint16 // class (the UDP payload size for OPT)
	rdlOff int    // offset of the 2-byte RDLENGTH
	end    int    // offset after the record
	addl   bool   // in the additional section
	last   bool   // last record of the message
}

// walkRecords calls fn for every resource record of msg, in order. It
// reports whether the message could be walked up to where fn stopped (fn
// returning false), or to the end, which must then be the end of msg.
func walkRecords(msg []byte, fn func(r rr) bool) bool {
	if len(msg) < headerLen {
		return false
	}
	qd := int(binary.BigEndian.Uint16(msg[4:]))
	an := int(binary.BigEndian.Uint16(msg[6:]))
	ns := int(binary.BigEndian.Uint16(msg[8:]))
	ar := int(binary.BigEndian.Uint16(msg[10:]))
	off := headerLen
	for range qd {
		var ok bool
		if off, ok = skipName(msg, off); !ok || off+4 > len(msg) {
			return false
		}
		off += 4
	}
	total := an + ns + ar
	for i := range total {
		var ok bool
		if off, ok = skipName(msg, off); !ok || off+10 > len(msg) {
			return false
		}
		r := rr{
			typ:    binary.BigEndian.Uint16(msg[off:]),
			class:  binary.BigEndian.Uint16(msg[off+2:]),
			rdlOff: off + 8,
			addl:   i >= an+ns,
			last:   i == total-1,
		}
		r.end = off + 10 + int(binary.BigEndian.Uint16(msg[off+8:]))
		if r.end > len(msg) {
			return false
		}
		off = r.end
		if !fn(r) {
			return true
		}
	}
	return off == len(msg)
}

// padQuery returns query padded with an EDNS(0) Padding option so that its
// length is a multiple of block (RFC 8467), or query itself when it cannot
// be padded safely: no OPT record (one is never added: the response would
// change), the OPT record is not the last one (inserting bytes could break
// the compression pointers of the records after it, and a TSIG must stay
// last and would no longer verify), or the message does not parse. An
// existing Padding option is replaced. The result is a new slice; query is
// never modified.
func padQuery(query []byte, block int) []byte {
	var opt rr
	found, bad := false, false
	walked := walkRecords(query, func(r rr) bool {
		switch r.typ {
		case typeOPT:
			if found || !r.addl {
				bad = true
				return false
			}
			opt, found = r, true
		case typeTSIG:
			bad = true
			return false
		}
		return true
	})
	if !walked || bad || !found || !opt.last {
		return query
	}
	rdata := query[opt.rdlOff+2 : opt.end]
	// The options of the query without its Padding options.
	kept := make([]byte, 0, len(rdata)+4+block)
	for o := 0; o < len(rdata); {
		if o+4 > len(rdata) {
			return query
		}
		code := binary.BigEndian.Uint16(rdata[o:])
		n := 4 + int(binary.BigEndian.Uint16(rdata[o+2:]))
		if o+n > len(rdata) {
			return query
		}
		if code != optPadding {
			kept = append(kept, rdata[o:o+n]...)
		}
		o += n
	}
	base := opt.rdlOff + 2 + len(kept) + 4 // with the Padding option header
	pad := (block - base%block) % block
	rdlen := len(kept) + 4 + pad
	if rdlen > 0xffff || base+pad > maxTCPMsg {
		return query
	}
	out := make([]byte, 0, base+pad)
	out = append(out, query[:opt.rdlOff]...)
	out = binary.BigEndian.AppendUint16(out, uint16(rdlen))
	out = append(out, kept...)
	out = binary.BigEndian.AppendUint16(out, optPadding)
	out = binary.BigEndian.AppendUint16(out, uint16(pad))
	return append(out, make([]byte, pad)...)
}

// udpLimit returns the largest response the sender of query accepts over
// UDP: the payload size of its OPT record (at least 512), or 512 without
// OPT.
func udpLimit(query []byte) int {
	limit := minUDPPayload
	walkRecords(query, func(r rr) bool {
		if r.typ == typeOPT && r.addl {
			limit = max(int(r.class), minUDPPayload)
			return false
		}
		return true
	})
	return limit
}

// fitUDP returns resp if it fits the UDP limit of query, otherwise a
// truncated response (TC set, the question only, no records) that makes
// the client retry over TCP (RFC 7766 section 5). Over TCP and TLS a
// resolver ignores the UDP size of the query, so a response that came
// over DoT may exceed what the app accepts over UDP.
func fitUDP(query, resp []byte) []byte {
	if len(resp) <= udpLimit(query) {
		return resp
	}
	return truncated(resp)
}

// truncated builds the truncated form of resp (at least headerLen bytes):
// its header with TC set and no records, and its first question if it
// parses.
func truncated(resp []byte) []byte {
	headerOnly := func() []byte {
		out := make([]byte, headerLen)
		copy(out, resp[:4])
		out[2] |= 0x02 // TC
		return out
	}
	var p dnsmessage.Parser
	h, err := p.Start(resp)
	if err != nil {
		return headerOnly()
	}
	h.Truncated = true
	q, err := p.Question()
	if err != nil {
		q = dnsmessage.Question{}
	}
	b := dnsmessage.NewBuilder(make([]byte, 0, minUDPPayload), h)
	if err == nil && (b.StartQuestions() != nil || b.Question(q) != nil) {
		return headerOnly()
	}
	out, err := b.Finish()
	if err != nil {
		return headerOnly()
	}
	return out
}

// retryableRcode reports whether resp carries an rcode after which the
// forwarders try the next server (finding 32 of docs/plans/M1.md §13):
// SERVFAIL (2), NOTIMP (4) or REFUSED (5), like the stub resolver of
// Android (res_send). NXDOMAIN and the other rcodes are final answers.
func retryableRcode(resp []byte) bool {
	if len(resp) < 4 {
		return false
	}
	switch resp[3] & 0x0f {
	case 2, 4, 5:
		return true
	}
	return false
}

// withID returns a copy of msg (at least 2 bytes) with the ID id.
func withID(msg []byte, id uint16) []byte {
	out := append([]byte(nil), msg...)
	binary.BigEndian.PutUint16(out, id)
	return out
}
