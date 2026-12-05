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
