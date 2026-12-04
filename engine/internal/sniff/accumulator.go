// SPDX-License-Identifier: GPL-3.0-or-later

// Package sniff names TCP flows from the first bytes sent by the app: the
// server_name, the first ALPN value and the presence of ECH from a TLS
// ClientHello, or the Host header of a plain HTTP/1.x request on port 80
// (ADR-042). It only parses: it never opens a socket nor waits for data.
//
// The forwarder writes every chunk to the upstream first and then hands
// it to a Sniffer, which keeps a copy only when the message spans several
// chunks, up to Limit bytes (HTTPLimit for HTTP). Nothing else of the
// stream is retained: no method, path, cookie or other header.
package sniff

// Limit is the most client bytes a Sniffer examines for a TLS ClientHello,
// record headers included (ClientHellos with post-quantum key shares span
// more than one segment, ADR-042). It also bounds the copy it keeps.
const Limit = 16 << 10

// HTTPLimit is the most client bytes examined for the Host header.
const HTTPLimit = 4 << 10

// Proto is what a Sniffer recognized.
type Proto uint8

// Recognized protocols.
const (
	// Unknown: neither a well-formed ClientHello nor an HTTP/1.x request
	// within the limits.
	Unknown Proto = iota
	// TLS: a complete, well-formed ClientHello.
	TLS
	// HTTP: an HTTP/1.x request line followed by headers.
	HTTP
)

// Result is the outcome of a Sniffer. Host is a validated, lower-case DNS
// name (never an IP literal) or empty.
type Result struct {
	Proto Proto
	// Host is the server_name (TLS) or the Host header without the port
	// (HTTP).
	Host string
	// ALPN is the first protocol offered in the ClientHello, if printable.
	ALPN string
	// ECH is true if the ClientHello carries an encrypted_client_hello
	// extension (0xfe0d). Its server_name is then the outer one: the
	// public name of the client-facing server, or the real name when the
	// extension is GREASE (RFC 9849, section 6.2).
	ECH bool
}

// mode is the parser a Sniffer runs.
type mode uint8

const (
	modeStart mode = iota // nothing seen yet
	modeTLS
	modeHTTP
	modeDone
)

// Sniffer examines the first bytes sent by the app on one TCP flow. The
// zero value only recognizes TLS; use New to allow HTTP. Not safe for
// concurrent use: the forwarder feeds it from the app -> upstream copy
// goroutine only.
type Sniffer struct {
	mode      mode
	allowHTTP bool
	res       Result
	tls       tlsState
	http      httpState
}

// New returns a Sniffer for a flow towards dstPort: the Host header is
// only looked for on port 80, a ClientHello on any port.
func New(dstPort uint16) Sniffer {
	return Sniffer{allowHTTP: dstPort == 80}
}

// Feed examines the next chunk sent by the app, after it has been
// forwarded. It returns true once the outcome is final; from then on Feed
// is a no-op and Result is valid. p is not retained.
func (s *Sniffer) Feed(p []byte) bool {
	if len(p) == 0 {
		return s.mode == modeDone
	}
	switch s.mode {
	case modeDone:
		return true
	case modeStart:
		switch {
		case p[0] == recordTypeHandshake:
			s.mode = modeTLS
		case s.allowHTTP:
			s.mode = modeHTTP
		default:
			s.finish(Result{})
			return true
		}
	}
	var (
		res  Result
		done bool
	)
	if s.mode == modeTLS {
		res, done = s.tls.feed(p)
	} else {
		res, done = s.http.feed(p)
	}
	if done {
		s.finish(res)
	}
	return done
}

// Done reports whether the outcome is final.
func (s *Sniffer) Done() bool { return s.mode == modeDone }

// Result returns the outcome; it is the zero Result until Done.
func (s *Sniffer) Result() Result { return s.res }

// finish records the outcome and drops the copied bytes.
func (s *Sniffer) finish(res Result) {
	s.mode = modeDone
	s.res = res
	s.tls = tlsState{}
	s.http = httpState{}
}

// HostName validates a DNS name with the rules of the flow names (ADR-067:
// ASCII labels of 1-63 [A-Za-z0-9_-], at most 253 characters, no IP
// literal) and returns it in lower case without the trailing dot. Other
// packages use it for the names that may be compared with a flow name,
// such as the ECH public names.
func HostName(b []byte) (string, bool) { return hostName(b) }

// hostName validates a DNS name from a server_name or a Host header and
// returns it in lower case. One trailing dot is accepted and removed. IP
// literals (an all-numeric last label, or any ':' or '[') are rejected:
// they are not names, and the flow already carries the address.
func hostName(b []byte) (string, bool) {
	if n := len(b); n > 0 && b[n-1] == '.' {
		b = b[:n-1]
	}
	if len(b) == 0 || len(b) > 253 {
		return "", false
	}
	upper := false
	label, labelDigits := 0, true
	for _, c := range b {
		switch {
		case c == '.':
			if label == 0 {
				return "", false
			}
			label, labelDigits = 0, true
			continue
		case c >= 'a' && c <= 'z', c == '-', c == '_':
			labelDigits = false
		case c >= 'A' && c <= 'Z':
			labelDigits, upper = false, true
		case c >= '0' && c <= '9':
		default:
			return "", false
		}
		label++
		if label > 63 {
			return "", false
		}
	}
	if label == 0 || labelDigits {
		return "", false
	}
	if !upper {
		return string(b), true
	}
	out := make([]byte, len(b))
	for i, c := range b {
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		out[i] = c
	}
	return string(out), true
}
