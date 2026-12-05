// SPDX-License-Identifier: GPL-3.0-or-later

package flow

import (
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"

	"go.uber.org/goleak"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

// recorder is an Emitter that keeps every event.
type recorder struct {
	mu  sync.Mutex
	evs []Event
}

func (r *recorder) Emit(ev *Event) {
	r.mu.Lock()
	r.evs = append(r.evs, *ev)
	r.mu.Unlock()
}

func (r *recorder) events() []Event {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]Event(nil), r.evs...)
}

func (r *recorder) ofKind(k Kind) []Event {
	var out []Event
	for _, ev := range r.events() {
		if ev.Kind == k {
			out = append(out, ev)
		}
	}
	return out
}

var (
	appSrc = netip.MustParseAddrPort("10.111.222.1:48211")
	dst    = netip.MustParseAddrPort("203.0.113.53:443")
)

func newTestTracker(t *testing.T, interval time.Duration) (*Tracker, *recorder) {
	t.Helper()
	rec := &recorder{}
	tr := NewTracker(rec, Options{UpdateInterval: interval})
	t.Cleanup(func() { tr.Close(ReasonStop) })
	return tr, rec
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}

func TestOpenUpdateClose(t *testing.T) {
	tr, rec := newTestTracker(t, 20*time.Millisecond)
	start := time.Now().Add(-time.Second)
	r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 10234, Start: start})
	if r == nil || r.ID != 1 {
		t.Fatalf("Open = %+v, want id 1", r)
	}
	opens := rec.ofKind(KindOpen)
	if len(opens) != 1 {
		t.Fatalf("flow_open events = %d, want 1", len(opens))
	}
	if o := opens[0]; o.Ts != start.UnixMilli() || o.Src != appSrc || o.Dst != dst || o.UID != 10234 || o.Proto != ProtoTCP {
		t.Errorf("flow_open = %+v", o)
	}

	r.AddUp(100)
	r.AddDown(1000)
	waitFor(t, "first update", func() bool { return len(rec.ofKind(KindUpdate)) == 1 })
	r.AddUp(50)
	waitFor(t, "second update", func() bool { return len(rec.ofKind(KindUpdate)) == 2 })
	ups := rec.ofKind(KindUpdate)
	if ups[0].Up != 100 || ups[0].Down != 1000 || ups[1].Up != 150 || ups[1].Down != 1000 {
		t.Errorf("updates = %+v, want absolute counters 100/1000 then 150/1000", ups)
	}

	if !r.Close(ReasonFIN, "ignored") {
		t.Fatal("first Close returned false")
	}
	if r.Close(ReasonRST, "") {
		t.Error("second Close returned true")
	}
	closes := rec.ofKind(KindClose)
	if len(closes) != 1 || closes[0].Up != 150 || closes[0].Down != 1000 || closes[0].Reason != ReasonFIN || closes[0].Err != "" {
		t.Errorf("flow_close = %+v, want fin 150/1000 without err", closes)
	}
	// Bytes after the close produce no update.
	r.AddUp(1)
	time.Sleep(60 * time.Millisecond)
	if n := len(rec.ofKind(KindUpdate)); n != 2 {
		t.Errorf("updates after close: %d, want 2", n)
	}
	if tr.Active() != 0 || tr.Opened() != 1 || tr.UIDUnknown() != 0 {
		t.Errorf("Active/Opened/UIDUnknown = %d/%d/%d", tr.Active(), tr.Opened(), tr.UIDUnknown())
	}
}

// TestUpdatesAtMostOncePerInterval: a flow with constant traffic gets one
// update per interval, not one per chunk.
func TestUpdatesAtMostOncePerInterval(t *testing.T) {
	const interval = 50 * time.Millisecond
	tr, rec := newTestTracker(t, interval)
	r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	start := time.Now()
	for time.Since(start) < 10*interval {
		r.AddUp(10)
		time.Sleep(time.Millisecond)
	}
	ups := rec.ofKind(KindUpdate)
	if len(ups) < 5 || len(ups) > 11 {
		t.Errorf("%d updates in 10 intervals, want about 10", len(ups))
	}
	for i := 1; i < len(ups); i++ {
		if ups[i].Up <= ups[i-1].Up {
			t.Errorf("update %d counter %d not above %d", i, ups[i].Up, ups[i-1].Up)
		}
	}
}

// TestNoTimerAtRest: the update timer fires only while a flow is dirty.
func TestNoTimerAtRest(t *testing.T) {
	const interval = 10 * time.Millisecond
	tr, rec := newTestTracker(t, interval)
	time.Sleep(10 * interval)
	if w := tr.Wakeups(); w != 0 {
		t.Fatalf("%d wakeups with no flow", w)
	}
	r := tr.Open(Open{Proto: ProtoUDP, Src: appSrc, Dst: dst, UID: 1})
	time.Sleep(10 * interval)
	if w := tr.Wakeups(); w != 0 {
		t.Fatalf("%d wakeups with an idle flow", w)
	}
	r.AddDown(5)
	waitFor(t, "update", func() bool { return len(rec.ofKind(KindUpdate)) == 1 })
	time.Sleep(3 * interval) // one more period may run if a kick raced
	w := tr.Wakeups()
	time.Sleep(20 * interval)
	if got := tr.Wakeups(); got != w || w > 2 {
		t.Errorf("wakeups went from %d to %d while the flow was idle", w, got)
	}
	if n := len(rec.ofKind(KindUpdate)); n != 1 {
		t.Errorf("%d updates, want 1 (no update without new bytes)", n)
	}
}

func TestFailedAndUIDUnknown(t *testing.T) {
	tr, rec := newTestTracker(t, time.Second)
	tr.Failed(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: UnknownUID}, ReasonDialFailed, "unreachable")
	evs := rec.events()
	if len(evs) != 2 || evs[0].Kind != KindOpen || evs[1].Kind != KindClose {
		t.Fatalf("events = %+v, want flow_open then flow_close", evs)
	}
	if evs[0].ID != evs[1].ID || evs[1].Reason != ReasonDialFailed || evs[1].Err != "unreachable" {
		t.Errorf("events = %+v", evs)
	}
	if tr.Opened() != 1 || tr.UIDUnknown() != 1 || tr.Active() != 0 {
		t.Errorf("Opened/UIDUnknown/Active = %d/%d/%d, want 1/1/0", tr.Opened(), tr.UIDUnknown(), tr.Active())
	}
	// The ids keep increasing across failed and open flows.
	if r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 5}); r.ID != 2 {
		t.Errorf("next id = %d, want 2", r.ID)
	}
}

func TestCloseClosesEveryFlow(t *testing.T) {
	rec := &recorder{}
	tr := NewTracker(rec, Options{UpdateInterval: time.Hour})
	var rs []*Record
	for i := range 5 {
		r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: int32(i)})
		r.AddUp(i + 1)
		rs = append(rs, r)
	}
	rs[0].Close(ReasonFIN, "")
	tr.Close(ReasonStop)
	tr.Close(ReasonStop) // idempotent
	closes := rec.ofKind(KindClose)
	if len(closes) != 5 {
		t.Fatalf("flow_close events = %d, want 5", len(closes))
	}
	stops := 0
	for _, c := range closes {
		if c.Reason == ReasonStop {
			stops++
			if c.Up != int64(c.ID) {
				t.Errorf("flow %d closed with up %d", c.ID, c.Up)
			}
		}
	}
	if stops != 4 {
		t.Errorf("%d flows closed with stop, want 4", stops)
	}
	if r := tr.Open(Open{}); r != nil {
		t.Error("Open after Close returned a record")
	}
	tr.Failed(Open{}, ReasonDialFailed, "other")
	if n := len(rec.events()); n != 10 {
		t.Errorf("events after Close: %d, want 10", n)
	}
}

// slowOpenEmitter is an Emitter that, on the first flow_open, signals
// entered and waits for release before recording it: it widens the gap
// between the registration of a flow and its flow_open.
type slowOpenEmitter struct {
	recorder
	once    sync.Once
	entered chan struct{}
	release chan struct{}
}

func (e *slowOpenEmitter) Emit(ev *Event) {
	if ev.Kind == KindOpen {
		e.once.Do(func() {
			close(e.entered)
			select {
			case <-e.release:
			case <-time.After(3 * time.Second):
			}
		})
	}
	e.recorder.Emit(ev)
}

// TestCloseRacingOpenKeepsOrder: a Close that runs while a flow is being
// opened (Stop after a stack timeout) must not emit its flow_close before
// its flow_open, and no event of the flow may follow the return of Close
// (the engine closes the event queue right after it).
func TestCloseRacingOpenKeepsOrder(t *testing.T) {
	for _, failed := range []bool{false, true} {
		em := &slowOpenEmitter{entered: make(chan struct{}), release: make(chan struct{})}
		tr := NewTracker(em, Options{UpdateInterval: time.Hour})
		opened := make(chan struct{})
		go func() {
			defer close(opened)
			o := Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1}
			if failed {
				tr.Failed(o, ReasonDialFailed, "other")
			} else {
				tr.Open(o)
			}
		}()
		<-em.entered
		closed := make(chan struct{})
		var atClose int
		go func() {
			defer close(closed)
			tr.Close(ReasonStop)
			atClose = len(em.events())
		}()
		// Give Close the time to overtake the pending flow_open; with the
		// right locking it waits for it instead.
		select {
		case <-closed:
		case <-time.After(100 * time.Millisecond):
		}
		close(em.release)
		<-opened
		<-closed
		evs := em.events()
		if len(evs) != 2 || evs[0].Kind != KindOpen || evs[1].Kind != KindClose || evs[0].ID != evs[1].ID {
			t.Errorf("failed=%v: events = %+v, want flow_open then flow_close", failed, evs)
		}
		if atClose != len(evs) {
			t.Errorf("failed=%v: %d of %d events emitted after Close returned", failed, len(evs)-atClose, len(evs))
		}
	}
}

func TestNilTrackerAndRecord(t *testing.T) {
	var tr *Tracker
	r := tr.Open(Open{})
	if r != nil {
		t.Fatal("nil tracker returned a record")
	}
	r.AddUp(1)
	r.AddDown(1)
	r.SetTLS("h2", false)
	if r.SetDomain("example.org", DomainSNI) || r.Close(ReasonFIN, "") || !r.Closed() {
		t.Error("nil record methods must be no-ops")
	}
	tr.Failed(Open{}, ReasonDialFailed, "other")
	tr.SetUpdateInterval(time.Second)
	tr.Close(ReasonStop)
	if tr.Opened() != 0 || tr.UIDUnknown() != 0 || tr.Active() != 0 || tr.Wakeups() != 0 || tr.Now().IsZero() {
		t.Error("nil tracker counters")
	}
}

func TestDomainPriorityAndTLS(t *testing.T) {
	tr, rec := newTestTracker(t, 10*time.Millisecond)
	r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1,
		Meta: Meta{Domain: "example.org", DomainSrc: DomainDNS}})
	if o := rec.ofKind(KindOpen)[0]; o.Meta.Domain != "example.org" || o.Meta.DomainSrc != DomainDNS {
		t.Errorf("flow_open meta = %+v", o.Meta)
	}
	if !r.SetDomain("www.example.org", DomainSNI) {
		t.Error("sni did not replace dns")
	}
	r.SetTLS("h2", false)
	// Metadata alone triggers an update.
	waitFor(t, "metadata update", func() bool { return len(rec.ofKind(KindUpdate)) == 1 })
	u := rec.ofKind(KindUpdate)[0]
	if u.Meta.Domain != "www.example.org" || u.Meta.DomainSrc != DomainSNI || !u.Meta.HasTLS || u.Meta.ALPN != "h2" || u.Meta.ECH {
		t.Errorf("update meta = %+v", u.Meta)
	}
	if r.SetDomain("other.example", DomainHTTP) || r.SetDomain("other.example", DomainDNS) {
		t.Error("a lower-priority source replaced sni")
	}
	if r.SetDomain("www.example.org", DomainSNI) {
		t.Error("the same name counted as a change")
	}
	if r.SetDomain("", DomainSNI) || r.SetDomain("x.example", "bogus") {
		t.Error("an empty name or an unknown source was accepted")
	}
	// Bytes only: the next update has no metadata.
	r.AddUp(3)
	waitFor(t, "byte update", func() bool { return len(rec.ofKind(KindUpdate)) == 2 })
	if u := rec.ofKind(KindUpdate)[1]; u.Meta != (Meta{}) || u.Up != 3 {
		t.Errorf("second update = %+v, want bytes only", u)
	}
	if m := r.Meta(); m.Domain != "www.example.org" || m.ALPN != "h2" {
		t.Errorf("Meta() = %+v", m)
	}
}

// TestSNIOuterAndECHFront: sni_outer wins over a dns name and gives way to
// sni and http (ADR-075: sni > http > sni_outer > dns); a dns name that
// arrives later is kept in dnsName and names only a flow without a name;
// the ECH front is reported in an update without touching the domain.
func TestSNIOuterAndECHFront(t *testing.T) {
	tr, rec := newTestTracker(t, 10*time.Millisecond)
	named := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1,
		Meta: Meta{Domain: "example.org", DomainSrc: DomainDNS, DNSName: "example.org"}})
	if !named.SetDomain("outer.example", DomainSNIOuter) {
		t.Error("sni_outer did not replace a dns name")
	}
	named.SetSNIOuter("outer.example")
	if m := named.Meta(); m.Domain != "outer.example" || m.DNSName != "example.org" || m.SNIOuter != "outer.example" {
		t.Errorf("Meta() = %+v", m)
	}
	if !named.SetDomain("www.example.org", DomainSNI) || named.SetDomain("outer.example", DomainSNIOuter) {
		t.Error("sni and sni_outer out of order")
	}
	bare := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	if !bare.SetDomain("outer.example", DomainSNIOuter) {
		t.Error("sni_outer did not name a flow without a name")
	}
	if bare.SetDomain("real.example", DomainDNS) {
		t.Error("a dns name replaced sni_outer")
	}
	bare.SetDNSName("real.example")
	if m := bare.Meta(); m.Domain != "outer.example" || m.DomainSrc != DomainSNIOuter || m.DNSName != "real.example" {
		t.Errorf("late dns name: Meta() = %+v", m)
	}
	late := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	late.SetDNSName("late.example")
	if m := late.Meta(); m.Domain != "late.example" || m.DomainSrc != DomainDNS || m.DNSName != "late.example" {
		t.Errorf("late dns name without a name: Meta() = %+v", m)
	}
	var lateUpd Meta
	waitFor(t, "dnsName update", func() bool {
		for _, u := range rec.ofKind(KindUpdate) {
			if u.ID == late.ID {
				lateUpd = u.Meta
				return true
			}
		}
		return false
	})
	js := string((&Event{Kind: KindUpdate, ID: late.ID, Meta: lateUpd}).AppendJSON(nil))
	if !strings.Contains(js, `"domain":"late.example","domainSrc":"dns"`) || !strings.Contains(js, `"dnsName":"late.example"`) {
		t.Errorf("flow_update JSON = %s", js)
	}
	front := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	front.SetTLS("h2", true)
	front.SetECHFront("cover.example")
	front.SetECHFront("cover.example") // no change, no second report
	var got Meta
	waitFor(t, "ech front update", func() bool {
		for _, u := range rec.ofKind(KindUpdate) {
			if u.ID == front.ID {
				got = u.Meta
				return true
			}
		}
		return false
	})
	if got.ECHFront != "cover.example" || got.DomainSrc != "" || !got.ECH {
		t.Errorf("ech front update = %+v", got)
	}
	if m := front.Meta(); m.Domain != "" || m.ECHFront != "cover.example" {
		t.Errorf("Meta() = %+v", m)
	}
	js = string((&Event{Kind: KindOpen, ID: 1, Meta: front.Meta()}).AppendJSON(nil))
	if !strings.Contains(js, `"domainSrc":"none"`) || !strings.Contains(js, `"echFront":"cover.example"`) {
		t.Errorf("flow_open JSON = %s", js)
	}
}

// TestNoUpdateAfterClose hammers a set of flows from several goroutines
// while they close: for every flow, flow_close is the last event and holds
// the final counters (run with -race).
func TestNoUpdateAfterClose(t *testing.T) {
	tr, rec := newTestTracker(t, time.Millisecond)
	const flows, writers, chunks = 20, 4, 500
	var wg sync.WaitGroup
	for range flows {
		r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
		var inner sync.WaitGroup
		for range writers {
			inner.Add(1)
			go func() {
				defer inner.Done()
				for range chunks {
					r.AddUp(1)
					r.AddDown(2)
				}
			}()
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			inner.Wait()
			r.Close(ReasonFIN, "")
		}()
	}
	wg.Wait()
	tr.Close(ReasonStop)
	last := map[uint32]Event{}
	for _, ev := range rec.events() {
		if prev, ok := last[ev.ID]; ok && prev.Kind == KindClose {
			t.Fatalf("flow %d: %s after flow_close", ev.ID, ev.Kind)
		}
		if ev.Kind == KindUpdate && ev.Up > writers*chunks {
			t.Fatalf("flow %d: update counter %d above the total", ev.ID, ev.Up)
		}
		last[ev.ID] = ev
	}
	for id, ev := range last {
		if ev.Kind != KindClose || ev.Up != writers*chunks || ev.Down != 2*writers*chunks {
			t.Errorf("flow %d ends with %+v", id, ev)
		}
	}
}

func TestSetUpdateInterval(t *testing.T) {
	tr, rec := newTestTracker(t, time.Hour)
	tr.SetUpdateInterval(0) // ignored
	tr.SetUpdateInterval(10 * time.Millisecond)
	r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	r.AddUp(1)
	waitFor(t, "update with the new interval", func() bool { return len(rec.ofKind(KindUpdate)) == 1 })
}

// TestGeoAtOpen: Options.Geo locates the destination of every flow at open,
// dial failures included, unless Meta.Geo is already set; a nil answer
// leaves flow_open without geo.
func TestGeoAtOpen(t *testing.T) {
	rec := &recorder{}
	var mu sync.Mutex
	var asked []netip.Addr
	located := Geo{CC: "XA", ASN: 4200000001, Org: "Synthetic Org A", Acc: "country"}
	tr := NewTracker(rec, Options{Geo: func(a netip.Addr) *Geo {
		mu.Lock()
		asked = append(asked, a)
		mu.Unlock()
		if a == dst.Addr() {
			g := located
			return &g
		}
		return nil
	}})
	defer tr.Close(ReasonStop)

	other := netip.MustParseAddrPort("[2a00:1::1]:443")
	preset := &Geo{Acc: "none"}
	tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst})
	tr.Failed(Open{Proto: ProtoUDP, Src: appSrc, Dst: dst}, ReasonDialFailed, "unreachable")
	tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: other})
	tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, Meta: Meta{Geo: preset}})

	opens := rec.ofKind(KindOpen)
	if len(opens) != 4 {
		t.Fatalf("flow_open events = %d, want 4", len(opens))
	}
	for i, want := range []*Geo{&located, &located, nil, preset} {
		got := opens[i].Meta.Geo
		if (got == nil) != (want == nil) || (got != nil && *got != *want) {
			t.Errorf("flow_open %d geo = %+v, want %+v", i, got, want)
		}
	}
	if s := string(opens[1].AppendJSON(nil)); !strings.Contains(s, `"geo":{"cc":"XA","asn":4200000001,"org":"Synthetic Org A","acc":"country"}`) {
		t.Errorf("flow_open JSON of the failed dial = %s", s)
	}
	if s := string(opens[2].AppendJSON(nil)); strings.Contains(s, `"geo"`) {
		t.Errorf("flow_open JSON without geo = %s", s)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(asked) != 3 || asked[0] != dst.Addr() || asked[1] != dst.Addr() || asked[2] != other.Addr() {
		t.Errorf("Geo called with %v, want the 3 destinations without a preset geo", asked)
	}
}

func BenchmarkRecordAddUp(b *testing.B) {
	rec := &recorder{}
	tr := NewTracker(rec, Options{UpdateInterval: time.Hour})
	defer tr.Close(ReasonStop)
	r := tr.Open(Open{Proto: ProtoTCP, Src: appSrc, Dst: dst, UID: 1})
	b.ReportAllocs()
	b.RunParallel(func(pb *testing.PB) {
		for pb.Next() {
			r.AddUp(1500)
		}
	})
}
