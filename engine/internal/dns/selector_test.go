// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	"context"
	"errors"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dnsfake"
)

// Address of the network DNS server in the selector tests.
var netSrv = netip.MustParseAddr("198.51.100.53")

// selectorEnv is a DoT resolver at srvA (with the certificate given by
// cert, or a valid one) and a network DNS server at netSrv.
type selectorEnv struct {
	*dotEnv
	clear *dnsfake.Server
	sel   *Selector
	dot   *DoTForwarder
}

func newSelectorEnv(t *testing.T, untrusted bool, h func([]byte) []byte) *selectorEnv {
	t.Helper()
	e := newDotEnv(t)
	if untrusted {
		e.roots = NewRootStore() // nothing verifies
	}
	e.server(srvA, h)
	clear := startServer(t, answer)
	e.dialer.m[netSrv] = clear.AddrPort()
	nf := NewNetworkForwarder(e.dialer.dialer(), time.Second, nil)
	nf.SetServers([]netip.Addr{netSrv})
	dot := e.forwarder(srvA)
	sel, err := NewSelector(nf, dot)
	if err != nil {
		t.Fatal(err)
	}
	return &selectorEnv{dotEnv: e, clear: clear, sel: sel, dot: dot}
}

// TestSelectorNoFallback: with dnsFallback "none" a failed DoT query is an
// error (SERVFAIL of the relay) and nothing reaches the network DNS; the
// second query, in the hold-down window, fails at once with the same
// class.
func TestSelectorNoFallback(t *testing.T) {
	e := newSelectorEnv(t, true, answer)
	e.sel.SetMode(true, false)
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)
	for _, tr := range []Transport{UDP, TCP} {
		if _, err := e.sel.Forward(context.Background(), q, tr); dotClass(err) != ErrClassTLSVerify {
			t.Errorf("transport %d: %v, want tls_verify", tr, err)
		}
	}
	if n := len(e.clear.Queries()); n != 0 {
		t.Errorf("%d queries in clear text without fallback", n)
	}
	if e.sel.Fallbacks() != 0 || e.dot.Failures() != 1 {
		t.Errorf("fallbacks/failures = %d/%d", e.sel.Fallbacks(), e.dot.Failures())
	}
}

// TestSelectorFallback: with dnsFallback "network" a failed DoT query goes
// in clear text to the network DNS, labelled fallback.
func TestSelectorFallback(t *testing.T) {
	e := newSelectorEnv(t, true, answer)
	e.sel.SetMode(true, true)
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)
	ans, err := e.sel.Forward(context.Background(), q, UDP)
	if err != nil || ans.Upstream != UpstreamFallback || !bytes.Equal(ans.Msg, answer(q)) {
		t.Fatalf("answer %+v, %v", ans, err)
	}
	if n := len(e.clear.Queries()); n != 1 {
		t.Errorf("network DNS got %d queries, want 1", n)
	}
	if e.sel.Fallbacks() != 1 {
		t.Errorf("fallbacks = %d", e.sel.Fallbacks())
	}
	// No network DNS server: nothing to fall back to, nothing counted.
	e.sel.network.SetServers(nil)
	if _, err := e.sel.Forward(context.Background(), q, UDP); err == nil {
		t.Error("answer without any server")
	}
	if e.sel.Fallbacks() != 1 {
		t.Errorf("fallbacks = %d after a query without servers", e.sel.Fallbacks())
	}
}

// TestSelectorResolverAnswerIsFinal: a SERVFAIL of the DoT resolver is an
// answer, never a reason to send the query in clear text.
func TestSelectorResolverAnswerIsFinal(t *testing.T) {
	e := newSelectorEnv(t, false, rcodeHandler(2))
	e.sel.SetMode(true, true)
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)
	ans, err := e.sel.Forward(context.Background(), q, UDP)
	if err != nil || ans.Upstream != UpstreamDoT || ans.Msg[3]&0x0f != 2 {
		t.Fatalf("answer %+v, %v", ans, err)
	}
	if n := len(e.clear.Queries()); n != 0 || e.sel.Fallbacks() != 0 {
		t.Errorf("%d queries in clear text, fallbacks %d", n, e.sel.Fallbacks())
	}
}

// TestSelectorCancelNoFallback: a query cut off by a network change or the
// stop is never sent in clear text.
func TestSelectorCancelNoFallback(t *testing.T) {
	e := newSelectorEnv(t, false, nil) // silent resolver
	e.sel.SetMode(true, true)
	ctx, cancel := context.WithCancel(context.Background())
	res := make(chan error, 1)
	go func() {
		_, err := e.sel.Forward(ctx, dnsfake.Query(5, "a.example.", dnsmessage.TypeA), UDP)
		res <- err
	}()
	waitFor(t, "query in flight", func() bool { return e.dot.Handshakes() == 1 })
	time.Sleep(20 * time.Millisecond)
	cancel()
	if err := <-res; err == nil {
		t.Error("answer after cancel")
	}
	if n := len(e.clear.Queries()); n != 0 || e.sel.Fallbacks() != 0 {
		t.Errorf("%d queries in clear text, fallbacks %d", n, e.sel.Fallbacks())
	}
}

// TestSelectorCutOffDial (B-1): a query cut off while the connection is
// being opened (a network change cancels its generation) leaves the dial
// to the other queries waiting for it: they get the DoT answer, nothing
// goes in clear text.
func TestSelectorCutOffDial(t *testing.T) {
	e := newSelectorEnv(t, false, answer)
	e.sel.SetMode(true, true)
	gate := make(chan struct{})
	e.dialer.gate = gate
	ctx1, cancel1 := context.WithCancel(context.Background())
	res1 := make(chan error, 1)
	go func() {
		_, err := e.sel.Forward(ctx1, dnsfake.Query(1, "a.example.", dnsmessage.TypeA), UDP)
		res1 <- err
	}()
	waitFor(t, "dial in progress", func() bool { return e.dialer.dials.Load() == 1 })
	q2 := dnsfake.Query(2, "b.example.", dnsmessage.TypeA)
	res2 := make(chan Answer, 1)
	go func() {
		ans, err := e.sel.Forward(context.Background(), q2, UDP)
		if err != nil {
			t.Errorf("second query: %v", err)
		}
		res2 <- ans
	}()
	waitFor(t, "second query", func() bool { return e.dot.Queries() == 2 })
	cancel1()
	if err := <-res1; !errors.Is(err, context.Canceled) {
		t.Errorf("first query: %v, want canceled", err)
	}
	close(gate)
	if ans := <-res2; ans.Upstream != UpstreamDoT || !bytes.Equal(ans.Msg, answer(q2)) {
		t.Errorf("second query: %+v", ans)
	}
	if n := len(e.clear.Queries()); n != 0 || e.sel.Fallbacks() != 0 || e.dot.Failures() != 0 {
		t.Errorf("clear queries/fallbacks/failures = %d/%d/%d", n, e.sel.Fallbacks(), e.dot.Failures())
	}
	if n := e.dialer.dials.Load(); n != 1 {
		t.Errorf("%d sockets, want one shared dial", n)
	}
}

// TestSelectorServerChangeInFlight (B-1): a query in flight when the
// resolver changes goes to the new resolver; when DoT is turned off by a
// switch to the network DNS it follows the new mode (not a fallback);
// when the forwarder closes it fails without a fallback.
func TestSelectorServerChangeInFlight(t *testing.T) {
	type env struct {
		*selectorEnv
		arrived chan struct{}
		release chan struct{}
	}
	setup := func(t *testing.T, fallback bool) env {
		arrived, release := make(chan struct{}, 8), make(chan struct{})
		h := func(q []byte) []byte {
			arrived <- struct{}{}
			<-release
			return answer(q)
		}
		e := newSelectorEnv(t, false, h)
		t.Cleanup(func() { close(release) }) // before the servers close
		e.sel.SetMode(true, fallback)
		return env{e, arrived, release}
	}
	inFlight := func(e env, q []byte) chan Answer {
		res := make(chan Answer, 1)
		go func() {
			ans, err := e.sel.Forward(context.Background(), q, UDP)
			if err != nil {
				ans.Upstream = "error: " + err.Error()
			}
			res <- ans
		}()
		<-e.arrived
		return res
	}
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)

	t.Run("new resolver", func(t *testing.T) {
		e := setup(t, true)
		b := e.server(srvB, answer)
		res := inFlight(e, q)
		e.dot.SetServer(&DoTServer{Name: dotName, Addrs: []netip.Addr{srvB}})
		if ans := <-res; ans.Upstream != UpstreamDoT || !bytes.Equal(ans.Msg, answer(q)) {
			t.Errorf("answer %+v", ans)
		}
		if len(b.Queries()) != 1 || len(e.clear.Queries()) != 0 || e.sel.Fallbacks() != 0 || e.dot.Failures() != 0 {
			t.Errorf("new resolver/clear queries/fallbacks/failures = %d/%d/%d/%d",
				len(b.Queries()), len(e.clear.Queries()), e.sel.Fallbacks(), e.dot.Failures())
		}
	})
	t.Run("network mode", func(t *testing.T) {
		e := setup(t, false)
		res := inFlight(e, q)
		e.sel.SetMode(false, false) // as Engine.applyDNS
		e.dot.SetServer(nil)
		if ans := <-res; ans.Upstream != UpstreamNetwork || !bytes.Equal(ans.Msg, answer(q)) {
			t.Errorf("answer %+v", ans)
		}
		if e.sel.Fallbacks() != 0 || e.dot.Failures() != 0 {
			t.Errorf("fallbacks/failures = %d/%d", e.sel.Fallbacks(), e.dot.Failures())
		}
	})
	t.Run("close", func(t *testing.T) {
		e := setup(t, true)
		res := inFlight(e, q)
		e.dot.Close()
		if ans := <-res; !strings.HasPrefix(ans.Upstream, "error") {
			t.Errorf("answer %+v after Close", ans)
		}
		if len(e.clear.Queries()) != 0 || e.sel.Fallbacks() != 0 {
			t.Errorf("clear queries/fallbacks = %d/%d", len(e.clear.Queries()), e.sel.Fallbacks())
		}
	})
}

// TestSelectorModes: network mode never touches DoT; DoT answers are
// labelled dot; over UDP a response larger than the limit of the query is
// truncated, over TCP it is complete.
func TestSelectorModes(t *testing.T) {
	big := func(q []byte) []byte {
		var rs []dnsmessage.Resource
		for i := range 40 {
			rs = append(rs, dnsfake.A("www.example.org.", 60, netip.AddrFrom4([4]byte{203, 0, 113, byte(i)})))
		}
		return dnsfake.Reply(q, rs, nil)
	}
	e := newSelectorEnv(t, false, big)
	q := dnsfake.Query(5, "www.example.org.", dnsmessage.TypeA)
	ans, err := e.sel.Forward(context.Background(), q, UDP)
	if err != nil || ans.Upstream != UpstreamNetwork || e.dot.Queries() != 0 {
		t.Fatalf("network mode: %+v, %v, dot queries %d", ans, err, e.dot.Queries())
	}
	e.sel.SetMode(true, false)
	ans, err = e.sel.Forward(context.Background(), q, TCP)
	if err != nil || ans.Upstream != UpstreamDoT || !bytes.Equal(ans.Msg, big(q)) {
		t.Fatalf("dot over tcp: %d bytes, %v", len(ans.Msg), err)
	}
	if len(ans.Msg) <= minUDPPayload {
		t.Fatalf("test response of %d bytes is not large", len(ans.Msg))
	}
	ans, err = e.sel.Forward(context.Background(), q, UDP)
	if err != nil || len(ans.Msg) > minUDPPayload || ans.Msg[2]&0x02 == 0 || msgID(ans.Msg) != 5 {
		t.Fatalf("dot over udp: %x, %v; want a truncated answer", ans.Msg, err)
	}
	// With EDNS(0) and a large enough size the response fits.
	qe := queryOPT(6, "www.example.org.", 4096)
	ans, err = e.sel.Forward(context.Background(), qe, UDP)
	if err != nil || ans.Msg[2]&0x02 != 0 {
		t.Fatalf("dot over udp with edns: TC set or %v", err)
	}
}
