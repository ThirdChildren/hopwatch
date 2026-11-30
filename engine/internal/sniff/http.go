// SPDX-License-Identifier: GPL-3.0-or-later

package sniff

import "bytes"

// maxMethodLen bounds the request method token (the longest registered
// methods are under 20 bytes).
const maxMethodLen = 20

// httpState finds the Host header of an HTTP/1.x request in the first
// HTTPLimit bytes. The request line is only checked for shape: method and
// target are never kept (ADR-042).
type httpState struct {
	buf []byte // copy of the request head, only if it spans chunks
}

// ParseHTTPHost parses the first bytes of a plain HTTP request. done is
// false if more bytes are needed; with done true, res.Proto is HTTP for an
// HTTP/1.x request (res.Host may still be empty) and Unknown otherwise.
// Only the first HTTPLimit bytes are examined.
func ParseHTTPHost(data []byte) (res Result, done bool) {
	var h httpState
	return h.feed(data)
}

// feed examines the next chunk. It returns done once the Host header or
// the end of the headers is found, the request is not HTTP/1.x, or
// HTTPLimit bytes have been examined.
func (h *httpState) feed(p []byte) (Result, bool) {
	if h.buf == nil {
		// Fast path: the head (or the Host line) in the first chunk.
		limited := len(p) >= HTTPLimit
		if limited {
			p = p[:HTTPLimit]
		}
		res, more := parseHTTP(p)
		if !more || limited {
			return res, true
		}
		h.buf = make([]byte, 0, HTTPLimit)
		h.buf = append(h.buf, p...)
		return Result{}, false
	}
	h.buf = append(h.buf, p[:min(len(p), HTTPLimit-len(h.buf))]...)
	res, more := parseHTTP(h.buf)
	if more && len(h.buf) < HTTPLimit {
		return Result{}, false
	}
	return res, true
}

// parseHTTP looks for the Host header in b, the start of the stream. more
// is true if b ends before an outcome is certain.
func parseHTTP(b []byte) (res Result, more bool) {
	line, rest, ok := cutLine(b)
	if !ok {
		return Result{}, methodPrefix(b)
	}
	if !requestLine(line) {
		return Result{}, false
	}
	for {
		line, rest, ok = cutLine(rest)
		if !ok {
			return Result{}, true
		}
		if len(line) == 0 { // end of the headers, no Host
			return Result{Proto: HTTP}, false
		}
		if len(line) >= 5 && bytes.EqualFold(line[:5], []byte("host:")) {
			host, _ := httpHost(line[5:])
			return Result{Proto: HTTP, Host: host}, false
		}
	}
}

// cutLine splits b at the first LF, dropping a CR before it.
func cutLine(b []byte) (line, rest []byte, ok bool) {
	i := bytes.IndexByte(b, '\n')
	if i < 0 {
		return nil, b, false
	}
	line, rest = b[:i], b[i+1:]
	if n := len(line); n > 0 && line[n-1] == '\r' {
		line = line[:n-1]
	}
	return line, rest, true
}

// methodPrefix reports whether b, an incomplete request line, may still
// become one: an upper-case method token, possibly followed by a space.
func methodPrefix(b []byte) bool {
	for i, c := range b {
		if c == ' ' {
			return i > 0
		}
		if c < 'A' || c > 'Z' || i >= maxMethodLen {
			return false
		}
	}
	return true
}

// requestLine checks the shape "METHOD SP target SP HTTP/1.x".
func requestLine(line []byte) bool {
	sp := bytes.IndexByte(line, ' ')
	last := bytes.LastIndexByte(line, ' ')
	if sp <= 0 || last <= sp+1 || !methodPrefix(line[:sp+1]) {
		return false
	}
	v := line[last+1:]
	return bytes.Equal(v, []byte("HTTP/1.1")) || bytes.Equal(v, []byte("HTTP/1.0"))
}

// httpHost returns the name of a Host header value without the port.
func httpHost(v []byte) (string, bool) {
	v = bytes.Trim(v, " \t")
	if len(v) == 0 || v[0] == '[' { // empty or IPv6 literal
		return "", false
	}
	if i := bytes.LastIndexByte(v, ':'); i >= 0 {
		port := v[i+1:]
		if len(port) > 5 {
			return "", false
		}
		for _, c := range port {
			if c < '0' || c > '9' {
				return "", false
			}
		}
		v = v[:i]
	}
	return hostName(v)
}
