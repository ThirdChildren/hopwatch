// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

// TLS constants (RFC 8446, RFC 6066, RFC 7301, RFC 9849).
const (
	recordHeaderLen          = 5
	recordTypeHandshake      = 0x16
	maxRecordLen             = 1 << 14 // TLSPlaintext.length
	handshakeHeaderLen       = 4
	handshakeTypeClientHello = 1

	extServerName = 0x0000
	extALPN       = 0x0010
	extECH        = 0xfe0d

	sniHostName = 0
)

// tlsState reassembles the ClientHello from the TLS records sent by the
// app, which may split it across records and segments. Record headers are
// parsed as they stream in; only handshake bytes are copied, and only when
// the ClientHello does not fit in the first chunk.
type tlsState struct {
	hdr  [recordHeaderLen]byte // header of the current record
	hdrN int                   // bytes of hdr received
	left int                   // payload bytes left in the current record
	seen int                   // client bytes examined, at most Limit
	hs   []byte                // copied handshake bytes
	need int                   // handshake header + body length, 0 until known
}

// ParseClientHello parses the first bytes sent by a TLS client. done is
// false if more bytes are needed; with done true, res.Proto is TLS for a
// well-formed ClientHello and Unknown otherwise. Only the first Limit
// bytes are examined.
func ParseClientHello(data []byte) (res Result, done bool) {
	var t tlsState
	return t.feed(data)
}

// feed examines the next chunk. It returns done once the ClientHello is
// complete, malformed, or larger than Limit.
func (t *tlsState) feed(p []byte) (Result, bool) {
	if t.seen == 0 {
		// Fast path: the whole ClientHello in the first chunk and record,
		// parsed in place without copying.
		if res, done := parseFirstChunk(p); done {
			return res, true
		}
	}
	truncated := false
	if room := Limit - t.seen; len(p) > room {
		p, truncated = p[:room], true
	}
	t.seen += len(p)
	for len(p) > 0 {
		if t.hdrN < recordHeaderLen {
			n := copy(t.hdr[t.hdrN:], p)
			t.hdrN += n
			p = p[n:]
			if t.hdrN < recordHeaderLen {
				break
			}
			l, ok := recordLen(t.hdr[:])
			if !ok {
				return Result{}, true
			}
			t.left = l
			continue
		}
		n := min(t.left, len(p))
		if !t.appendHandshake(p[:n]) {
			return Result{}, true
		}
		p = p[n:]
		if t.left -= n; t.left == 0 {
			t.hdrN = 0
		}
		if t.need > 0 && len(t.hs) >= t.need {
			return parseHello(t.hs[handshakeHeaderLen:t.need]), true
		}
	}
	if truncated || t.seen >= Limit {
		return Result{}, true
	}
	return Result{}, false
}

// appendHandshake copies handshake bytes. Once the handshake header is
// known the buffer is sized exactly, so a flow never holds more than the
// ClientHello it announced (at most Limit bytes). It returns false if the
// message is not a ClientHello or cannot fit in Limit.
func (t *tlsState) appendHandshake(b []byte) bool {
	if t.need == 0 {
		var h [handshakeHeaderLen]byte
		n := copy(h[:], t.hs)
		n += copy(h[n:], b)
		if h[0] != handshakeTypeClientHello {
			return false
		}
		if n == handshakeHeaderLen {
			t.need = handshakeHeaderLen + (int(h[1])<<16 | int(h[2])<<8 | int(h[3]))
			// The records carrying it need at least one header.
			if t.need > Limit-recordHeaderLen {
				return false
			}
			if cap(t.hs) < t.need {
				hs := make([]byte, len(t.hs), t.need)
				copy(hs, t.hs)
				t.hs = hs
			}
		}
	}
	if t.need > 0 {
		b = b[:min(len(b), t.need-len(t.hs))]
	}
	t.hs = append(t.hs, b...)
	return true
}

// parseFirstChunk parses a ClientHello contained in the first record of
// the first chunk. done is false if it is not there entirely.
func parseFirstChunk(p []byte) (Result, bool) {
	const hdrs = recordHeaderLen + handshakeHeaderLen
	if len(p) < hdrs {
		return Result{}, false
	}
	l, ok := recordLen(p)
	if !ok || p[recordHeaderLen] != handshakeTypeClientHello {
		return Result{}, true
	}
	n := int(p[6])<<16 | int(p[7])<<8 | int(p[8])
	if handshakeHeaderLen+n > l || len(p) < hdrs+n {
		return Result{}, false
	}
	return parseHello(p[hdrs : hdrs+n]), true
}

// recordLen validates a TLS record header for a ClientHello and returns
// the payload length.
func recordLen(h []byte) (int, bool) {
	// legacy_record_version is 0x0301 or 0x0303 in practice; accept any
	// 3.x up to TLS 1.3.
	if h[0] != recordTypeHandshake || h[1] != 3 || h[2] > 4 {
		return 0, false
	}
	l := int(h[3])<<8 | int(h[4])
	// Zero-length handshake fragments are forbidden (RFC 8446, 5.1).
	if l == 0 || l > maxRecordLen {
		return 0, false
	}
	return l, true
}

// parseHello parses a ClientHello body (after the handshake header). It
// returns a Result with Proto TLS if the body is well formed, the zero
// Result otherwise.
func parseHello(body []byte) Result {
	r := reader{b: body}
	r.next(2 + 32) // legacy_version, random
	if sid := r.vec8(); len(sid) > 32 {
		return Result{}
	}
	if cs := r.vec16(); len(cs) < 2 || len(cs)%2 != 0 {
		return Result{}
	}
	if cm := r.vec8(); len(cm) < 1 {
		return Result{}
	}
	if r.bad {
		return Result{}
	}
	res := Result{Proto: TLS}
	if len(r.b) == 0 {
		return res // no extensions (TLS 1.2 and older)
	}
	exts := reader{b: r.vec16()}
	if r.bad || len(r.b) != 0 {
		return Result{}
	}
	gotSNI, gotALPN := false, false
	for len(exts.b) > 0 {
		typ := exts.u16()
		data := exts.vec16()
		if exts.bad {
			return Result{}
		}
		switch typ {
		case extServerName:
			if !gotSNI {
				gotSNI = true
				res.Host = serverName(data)
			}
		case extALPN:
			if !gotALPN {
				gotALPN = true
				res.ALPN = firstALPN(data)
			}
		case extECH:
			res.ECH = true
		}
	}
	return res
}

// serverName returns the first host_name of a server_name extension, if
// it is a valid DNS name.
func serverName(data []byte) string {
	r := reader{b: data}
	list := reader{b: r.vec16()}
	for !list.bad && len(list.b) > 0 {
		typ := list.u8()
		name := list.vec16()
		if list.bad {
			break
		}
		if typ == sniHostName {
			host, _ := hostName(name)
			return host
		}
	}
	return ""
}

// firstALPN returns the first protocol of an ALPN extension if it is
// printable ASCII, else "".
func firstALPN(data []byte) string {
	r := reader{b: data}
	list := reader{b: r.vec16()}
	p := list.vec8()
	if list.bad || len(p) == 0 {
		return ""
	}
	for _, c := range p {
		if c < 0x21 || c > 0x7e {
			return ""
		}
	}
	return string(p)
}

// reader is a bounds-checked cursor over a TLS structure. After the first
// out-of-range read bad is set and every read returns nothing.
type reader struct {
	b   []byte
	bad bool
}

func (r *reader) next(n int) []byte {
	if r.bad || n > len(r.b) {
		r.bad = true
		return nil
	}
	out := r.b[:n:n]
	r.b = r.b[n:]
	return out
}

func (r *reader) u8() int {
	b := r.next(1)
	if b == nil {
		return 0
	}
	return int(b[0])
}

func (r *reader) u16() int {
	b := r.next(2)
	if b == nil {
		return 0
	}
	return int(b[0])<<8 | int(b[1])
}

func (r *reader) vec8() []byte  { return r.next(r.u8()) }
func (r *reader) vec16() []byte { return r.next(r.u16()) }
