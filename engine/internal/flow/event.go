// SPDX-License-Identifier: GPL-3.0-or-later

package flow

import (
	"net/netip"
	"strconv"
	"unicode/utf8"
)

// Kind is the type of a flow event.
type Kind uint8

// Flow event kinds, encoded as the "t" field.
const (
	KindOpen Kind = iota + 1
	KindUpdate
	KindClose
)

func (k Kind) String() string {
	switch k {
	case KindOpen:
		return "flow_open"
	case KindUpdate:
		return "flow_update"
	case KindClose:
		return "flow_close"
	default:
		return "flow_unknown"
	}
}

// Event is a flow_open, flow_update or flow_close event (docs/ENGINE_API.md,
// "Eventi"). It is a plain value: the event queue copies it and may merge
// two updates of the same flow (Merge).
type Event struct {
	Kind Kind
	ID   uint32
	// Ts is in ms since the Unix epoch (UTC).
	Ts int64

	// flow_open only.
	Proto    uint8
	Src, Dst netip.AddrPort
	UID      int32

	// flow_update and flow_close: absolute counters, never deltas.
	Up, Down int64

	// flow_close only. Err is set with ReasonDialFailed.
	Reason Reason
	Err    string

	// flow_open: the metadata known at open; flow_update: the metadata
	// that changed.
	Meta Meta
}

// Merge folds a later flow_update of the same flow into e (also an update):
// the counters and the timestamp are the newest, metadata fields set in
// either survive, the newer winning. No byte is lost because the counters
// are absolute.
func (e *Event) Merge(later *Event) {
	e.Ts = later.Ts
	e.Up, e.Down = later.Up, later.Down
	later.Meta.mergeInto(&e.Meta)
}

// AppendJSON appends the JSON object of the event to b. Field presence
// follows docs/ENGINE_API.md: flow_open always has domainSrc ("none" when
// no name is known), flow_close always has up and down, optional fields
// are omitted when unset.
func (e *Event) AppendJSON(b []byte) []byte {
	b = append(b, `{"t":"`...)
	b = append(b, e.Kind.String()...)
	b = append(b, `","id":`...)
	b = strconv.AppendUint(b, uint64(e.ID), 10)
	b = append(b, `,"ts":`...)
	b = strconv.AppendInt(b, e.Ts, 10)
	switch e.Kind {
	case KindOpen:
		b = append(b, `,"proto":`...)
		b = strconv.AppendUint(b, uint64(e.Proto), 10)
		b = append(b, `,"src":"`...)
		b = e.Src.AppendTo(b)
		b = append(b, `","dst":"`...)
		b = e.Dst.AppendTo(b)
		b = append(b, `","uid":`...)
		b = strconv.AppendInt(b, int64(e.UID), 10)
		src := e.Meta.DomainSrc
		if src == "" || e.Meta.Domain == "" {
			src = DomainNone
		} else {
			b = appendStringField(b, "domain", e.Meta.Domain)
		}
		b = appendStringField(b, "domainSrc", src)
		b = appendTLS(b, &e.Meta)
		b = appendNames(b, &e.Meta)
		b = appendGeo(b, e.Meta.Geo)
	case KindUpdate:
		b = appendCounters(b, e.Up, e.Down)
		if e.Meta.DomainSrc != "" {
			if e.Meta.Domain != "" {
				b = appendStringField(b, "domain", e.Meta.Domain)
			}
			b = appendStringField(b, "domainSrc", e.Meta.DomainSrc)
		}
		b = appendTLS(b, &e.Meta)
		b = appendNames(b, &e.Meta)
		b = appendGeo(b, e.Meta.Geo)
	case KindClose:
		b = appendCounters(b, e.Up, e.Down)
		b = appendStringField(b, "reason", string(e.Reason))
		if e.Err != "" {
			b = appendStringField(b, "err", e.Err)
		}
	}
	return append(b, '}')
}

func appendCounters(b []byte, up, down int64) []byte {
	b = append(b, `,"up":`...)
	b = strconv.AppendInt(b, up, 10)
	b = append(b, `,"down":`...)
	return strconv.AppendInt(b, down, 10)
}

func appendTLS(b []byte, m *Meta) []byte {
	if !m.HasTLS {
		return b
	}
	if m.ALPN != "" {
		b = appendStringField(b, "alpn", m.ALPN)
	}
	b = append(b, `,"ech":`...)
	return strconv.AppendBool(b, m.ECH)
}

// appendNames appends the name candidates other than the domain
// (ADR-075): echFront, sniOuter and dnsName, each when set.
func appendNames(b []byte, m *Meta) []byte {
	if m.ECHFront != "" {
		b = appendStringField(b, "echFront", m.ECHFront)
	}
	if m.SNIOuter != "" {
		b = appendStringField(b, "sniOuter", m.SNIOuter)
	}
	if m.DNSName != "" {
		b = appendStringField(b, "dnsName", m.DNSName)
	}
	return b
}

func appendGeo(b []byte, g *Geo) []byte {
	if g == nil {
		return b
	}
	b = append(b, `,"geo":{`...)
	first := true
	field := func(name string) {
		if !first {
			b = append(b, ',')
		}
		first = false
		b = append(b, '"')
		b = append(b, name...)
		b = append(b, `":`...)
	}
	if g.CC != "" {
		field("cc")
		b = AppendJSONString(b, g.CC)
	}
	if g.ASN != 0 {
		field("asn")
		b = strconv.AppendUint(b, uint64(g.ASN), 10)
	}
	if g.Org != "" {
		field("org")
		b = AppendJSONString(b, g.Org)
	}
	if g.Acc != "" {
		field("acc")
		b = AppendJSONString(b, g.Acc)
	}
	return append(b, '}')
}

func appendStringField(b []byte, name, v string) []byte {
	b = append(b, `,"`...)
	b = append(b, name...)
	b = append(b, `":`...)
	return AppendJSONString(b, v)
}

const hexDigits = "0123456789abcdef"

// AppendJSONString appends s as a JSON string. Control characters are
// escaped, invalid UTF-8 becomes U+FFFD, and <, > and & are left as they
// are (the payload is never embedded in HTML).
func AppendJSONString(b []byte, s string) []byte {
	b = append(b, '"')
	start := 0
	for i := 0; i < len(s); {
		c := s[i]
		if c < utf8.RuneSelf {
			if c >= 0x20 && c != '"' && c != '\\' {
				i++
				continue
			}
			b = append(b, s[start:i]...)
			switch c {
			case '"', '\\':
				b = append(b, '\\', c)
			case '\n':
				b = append(b, '\\', 'n')
			case '\r':
				b = append(b, '\\', 'r')
			case '\t':
				b = append(b, '\\', 't')
			default:
				b = append(b, '\\', 'u', '0', '0', hexDigits[c>>4], hexDigits[c&0xf])
			}
			i++
			start = i
			continue
		}
		r, size := utf8.DecodeRuneInString(s[i:])
		if r == utf8.RuneError && size == 1 {
			b = append(b, s[start:i]...)
			b = append(b, `�`...)
			i += size
			start = i
			continue
		}
		// U+2028 and U+2029 are valid JSON but break some JavaScript
		// parsers; escape them as encoding/json does.
		if r == ' ' || r == ' ' {
			b = append(b, s[start:i]...)
			b = append(b, '\\', 'u', '2', '0', '2', hexDigits[r&0xf])
			i += size
			start = i
			continue
		}
		i += size
	}
	b = append(b, s[start:]...)
	return append(b, '"')
}
