// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"context"
	"encoding/binary"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

func TestPadQuery(t *testing.T) {
	plain := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)
	if got := padQuery(plain, PaddingBlock); !bytes.Equal(got, plain) {
		t.Errorf("query without OPT padded: %x", got)
	}
	edns := queryOPT(2, "www.example.org.", 1232)
	orig := append([]byte(nil), edns...)
	got := padQuery(edns, PaddingBlock)
	if !bytes.Equal(edns, orig) {
		t.Error("padQuery modified its input")
	}
	if len(got)%PaddingBlock != 0 || !hasPadding(t, got) {
		t.Fatalf("padded query of %d bytes", len(got))
	}
	// Padding again replaces the option: same length.
	if again := padQuery(got, PaddingBlock); len(again) != len(got) {
		t.Errorf("re-padded to %d bytes, want %d", len(again), len(got))
	}
	// A query that is already a multiple of the block still gets the
	// option (of the length that keeps it a multiple).
	for name := "a."; len(name) < 200; name = "a" + name {
		q := queryOPT(3, name, 1232)
		p := padQuery(q, PaddingBlock)
		if len(p)%PaddingBlock != 0 {
			t.Fatalf("name %q: %d bytes", name, len(p))
		}
	}

	// OPT not last: unchanged.
	notLast := optThenA(t)
	if got := padQuery(notLast, PaddingBlock); !bytes.Equal(got, notLast) {
		t.Error("query with a record after OPT padded")
	}
	// Truncated or garbage: unchanged, no panic.
	for i := range len(got) {
		_ = padQuery(got[:i], PaddingBlock)
	}
	garbage := append([]byte(nil), edns...)
	binary.BigEndian.PutUint16(garbage[10:], 9) // ARCOUNT larger than the records
	if p := padQuery(garbage, PaddingBlock); !bytes.Equal(p, garbage) {
		t.Error("malformed query padded")
	}
}

// optThenA builds a query whose additional section holds an OPT record and
// then an A record.
func optThenA(t *testing.T) []byte {
	t.Helper()
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: 4})
	_ = b.StartQuestions()
	_ = b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName("a.example."), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	_ = b.StartAdditionals()
	var h dnsmessage.ResourceHeader
	_ = h.SetEDNS0(1232, dnsmessage.RCodeSuccess, false)
	if err := b.OPTResource(h, dnsmessage.OPTResource{}); err != nil {
		t.Fatal(err)
	}
	if err := b.AResource(dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName("a.example."), Class: dnsmessage.ClassINET}, dnsmessage.AResource{}); err != nil {
		t.Fatal(err)
	}
	msg, err := b.Finish()
	if err != nil {
		t.Fatal(err)
	}
	return msg
}

func TestUDPLimitAndTruncation(t *testing.T) {
	if l := udpLimit(dnsfake.Query(1, "a.example.", dnsmessage.TypeA)); l != 512 {
		t.Errorf("limit without OPT = %d", l)
	}
	if l := udpLimit(queryOPT(1, "a.example.", 1232)); l != 1232 {
		t.Errorf("limit with OPT 1232 = %d", l)
	}
	if l := udpLimit(queryOPT(1, "a.example.", 100)); l != 512 {
		t.Errorf("limit with OPT 100 = %d, want the floor 512", l)
	}
	q := dnsfake.Query(7, "a.example.", dnsmessage.TypeA)
	small := answer(q)
	if got := fitUDP(q, small); !bytes.Equal(got, small) {
		t.Error("small response changed")
	}
	big := append(append([]byte(nil), small...), make([]byte, 600)...)
	tr := fitUDP(q, big)
	var p dnsmessage.Parser
	h, err := p.Start(tr)
	if err != nil || !h.Truncated || h.ID != 7 || !h.Response {
		t.Fatalf("truncated %x: %+v %v", tr, h, err)
	}
	if qq, err := p.Question(); err != nil || qq.Name.String() != "a.example." {
		t.Errorf("question %v %v", qq, err)
	}
	if _, err := p.Question(); err != dnsmessage.ErrSectionDone {
		t.Errorf("more than one question: %v", err)
	}
	if _, err := p.AnswerHeader(); err != dnsmessage.ErrSectionDone {
		t.Errorf("answers in a truncated response: %v", err)
	}
	// A header alone.
	hdr := truncated(big[:headerLen])
	if len(hdr) != headerLen || hdr[2]&0x02 == 0 {
		t.Errorf("truncated header %x", hdr)
	}
}

func TestRetryableRcode(t *testing.T) {
	q := dnsfake.Query(1, "a.example.", dnsmessage.TypeA)
	for rc, want := range map[byte]bool{0: false, 1: false, 2: true, 3: false, 4: true, 5: true, 6: false} {
		r := answer(q)
		r[3] = r[3]&0xf0 | rc
		if got := retryableRcode(r); got != want {
			t.Errorf("rcode %d: %v", rc, got)
		}
	}
	if retryableRcode([]byte{1, 2}) {
		t.Error("short message retryable")
	}
}

// TestNetworkRcodeRetry (finding 32): in network mode a server answering
// REFUSED, SERVFAIL or NOTIMP is followed by the next one; if every
// server answers so, the last answer is returned; the preferred server
// stays the one that gave final answers.
func TestNetworkRcodeRetry(t *testing.T) {
	refused := startServer(t, dnsfake.Handler(rcodeHandler(5)))
	servfail := startServer(t, dnsfake.Handler(rcodeHandler(2)))
	good := startServer(t, answer)
	d := &countingDialer{m: map[netip.Addr]netip.AddrPort{srvA: refused.AddrPort(), srvB: servfail.AddrPort(), srvC: good.AddrPort()}}
	f := NewNetworkForwarder(d.dialer(), time.Second, nil)
	q := dnsfake.Query(8, "www.example.org.", dnsmessage.TypeA)
	for _, tr := range []Transport{UDP, TCP} {
		f.SetServers([]netip.Addr{srvA, srvB, srvC})
		ans, err := f.Forward(context.Background(), q, tr)
		if err != nil || !bytes.Equal(ans.Msg, answer(q)) {
			t.Errorf("transport %d: %x, %v; want the answer of the third server", tr, ans.Msg, err)
		}
		f.SetServers([]netip.Addr{srvA, srvB})
		ans, err = f.Forward(context.Background(), q, tr)
		if err != nil || ans.Msg[3]&0x0f != 2 {
			t.Errorf("transport %d: %x, %v; want the last answer (SERVFAIL)", tr, ans.Msg, err)
		}
	}
	// NXDOMAIN is final.
	nx := startServer(t, dnsfake.Handler(rcodeHandler(3)))
	d.m[srvA] = nx.AddrPort()
	f.SetServers([]netip.Addr{srvA, srvC})
	n := len(good.Queries())
	if ans, err := f.Forward(context.Background(), q, UDP); err != nil || ans.Msg[3]&0x0f != 3 {
		t.Errorf("NXDOMAIN: %x, %v", ans.Msg, err)
	}
	if len(good.Queries()) != n {
		t.Error("NXDOMAIN was retried")
	}
}

func FuzzPadQuery(f *testing.F) {
	f.Add(dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA))
	f.Add(queryOPT(2, "www.example.org.", 1232))
	f.Fuzz(func(t *testing.T, q []byte) {
		orig := append([]byte(nil), q...)
		p := padQuery(q, PaddingBlock)
		if !bytes.Equal(q, orig) {
			t.Fatal("input modified")
		}
		if bytes.Equal(p, q) {
			return
		}
		if len(p)%PaddingBlock != 0 || !bytes.Equal(p[:headerLen], q[:headerLen]) {
			t.Fatalf("padded to %d bytes, header %x", len(p), p[:headerLen])
		}
		if !walkRecords(p, func(rr) bool { return true }) {
			t.Fatal("padded query does not walk")
		}
		_ = udpLimit(q)
		if len(q) >= headerLen {
			_ = truncated(q)
		}
	})
}

// FuzzFitUDP (B-5): for any query and any response of at least a header
// (the reader drops shorter ones), the result has at least a header and
// fits the UDP limit of the query, or has TC set (and then never exceeds
// it either); it keeps the ID of the response, and the inputs are not
// modified.
func FuzzFitUDP(f *testing.F) {
	q := dnsfake.Query(1, "www.example.org.", dnsmessage.TypeA)
	qe := queryOPT(2, "www.example.org.", 1232)
	var rs []dnsmessage.Resource
	for i := range 40 {
		rs = append(rs, dnsfake.A("www.example.org.", 60, netip.AddrFrom4([4]byte{203, 0, 113, byte(i)})))
	}
	big := dnsfake.Reply(q, rs, nil)
	f.Add(q, dnsfake.Reply(q, nil, nil))
	f.Add(q, big)
	f.Add(qe, big)
	f.Add([]byte{}, big)
	f.Add(q, append(bytes.Clone(big[:headerLen]), make([]byte, 600)...))
	f.Fuzz(func(t *testing.T, query, resp []byte) {
		if len(resp) < headerLen {
			return
		}
		origQ, origR := bytes.Clone(query), bytes.Clone(resp)
		out := fitUDP(query, resp)
		if !bytes.Equal(query, origQ) || !bytes.Equal(resp, origR) {
			t.Fatal("input modified")
		}
		limit := udpLimit(query)
		if len(out) < headerLen {
			t.Fatalf("result of %d bytes", len(out))
		}
		if len(out) > limit {
			t.Fatalf("result of %d bytes over the limit %d (TC %v)", len(out), limit, out[2]&0x02 != 0)
		}
		if len(out) != len(resp) && out[2]&0x02 == 0 {
			t.Fatal("changed response without TC")
		}
		if msgID(out) != msgID(resp) {
			t.Fatalf("ID %x, want %x", msgID(out), msgID(resp))
		}
	})
}
