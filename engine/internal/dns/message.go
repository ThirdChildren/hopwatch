// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"encoding/binary"

	"golang.org/x/net/dns/dnsmessage"
)

// headerLen is the size of the fixed DNS header (RFC 1035 section 4.1.1).
const headerLen = 12

// flagQR is the QR bit of the header flags (a response).
const flagQR = 0x8000

// isQuery reports whether msg can be relayed as a query: a complete header
// with the QR bit clear. Everything else of the message is passed on as it
// is (the relay is transparent, ADR-039 point 3).
func isQuery(msg []byte) bool {
	return len(msg) >= headerLen && binary.BigEndian.Uint16(msg[2:])&flagQR == 0
}

// msgID returns the ID of a message of at least headerLen bytes.
func msgID(msg []byte) uint16 { return binary.BigEndian.Uint16(msg) }

// isResponseTo reports whether resp is a response to a query with ID id: a
// complete header, the same ID and the QR bit set.
func isResponseTo(resp []byte, id uint16) bool {
	return len(resp) >= headerLen && msgID(resp) == id && binary.BigEndian.Uint16(resp[2:])&flagQR != 0
}

// servFail builds the SERVFAIL the engine sends when no server answered
// (origin "engine" in the dns events of P5b): the ID, opcode and RD bit of
// the query, RA set and its first question, if it can be parsed. The query
// must satisfy isQuery.
func servFail(query []byte) []byte {
	var p dnsmessage.Parser
	h, err := p.Start(query)
	if err != nil {
		// Unparseable beyond the header: answer with the header alone.
		h = dnsmessage.Header{ID: msgID(query), OpCode: dnsmessage.OpCode(query[2] >> 3 & 0xf), RecursionDesired: query[2]&1 != 0}
	}
	resp := dnsmessage.Header{
		ID: h.ID, Response: true, OpCode: h.OpCode, RecursionDesired: h.RecursionDesired,
		RecursionAvailable: true, RCode: dnsmessage.RCodeServerFailure,
	}
	b := dnsmessage.NewBuilder(make([]byte, 0, 512), resp)
	if err == nil {
		if q, qerr := p.Question(); qerr == nil {
			if b.StartQuestions() == nil && b.Question(q) == nil {
				if out, ferr := b.Finish(); ferr == nil {
					return out
				}
			}
			b = dnsmessage.NewBuilder(make([]byte, 0, headerLen), resp)
		}
	}
	out, ferr := b.Finish()
	if ferr != nil {
		// Unreachable: a header alone always fits. Keep a valid answer.
		out = make([]byte, headerLen)
		binary.BigEndian.PutUint16(out, h.ID)
		binary.BigEndian.PutUint16(out[2:], flagQR|0x80|uint16(dnsmessage.RCodeServerFailure))
	}
	return out
}

// scanECHNames calls fn with every ECH public name published in the HTTPS
// (type 65) and SVCB (type 64) records of the answer and additional
// sections of resp, with the TTL of the record, at most maxNamesPerMessage
// names. Records that do not parse are skipped; a message that does not
// parse ends the scan. Only the "ech" parameter is read.
func scanECHNames(resp []byte, fn func(name string, ttl uint32)) {
	var p dnsmessage.Parser
	if _, err := p.Start(resp); err != nil {
		return
	}
	if err := p.SkipAllQuestions(); err != nil {
		return
	}
	n := 0
	emit := func(h dnsmessage.ResourceHeader, r dnsmessage.SVCBResource) {
		v, ok := r.GetParam(dnsmessage.SVCParamECH)
		if !ok {
			return
		}
		ParseECHConfigList(v, func(name string) {
			if n < maxNamesPerMessage {
				n++
				fn(name, h.TTL)
			}
		})
	}
	// Answers, then additionals (authorities never carry HTTPS or SVCB
	// records of interest).
	for {
		h, err := p.AnswerHeader()
		if err != nil {
			break
		}
		if !svcbRecord(&p, h, emit) && p.SkipAnswer() != nil {
			return
		}
	}
	if err := p.SkipAllAuthorities(); err != nil {
		return
	}
	for {
		h, err := p.AdditionalHeader()
		if err != nil {
			return
		}
		if !svcbRecord(&p, h, emit) && p.SkipAdditional() != nil {
			return
		}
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
