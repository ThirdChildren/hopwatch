// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"encoding/json"
	"errors"
	"net/netip"
	"testing"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"

	"github.com/ThirdChildren/hopwatch/engine/internal/engine"
	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/mmdbfix"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

type fakeController struct{}

func (fakeController) Protect(int32) bool { return true }
func (fakeController) OwnerUID(int32, string, int32, string, int32) int32 {
	return -1
}

type fakeSink struct{}

func (fakeSink) OnEvents([]byte) {}

// tunPair returns a connected socket pair standing in for the TUN fd: the
// first fd is handed to Start, the second (non-blocking) stays with the test
// to observe whether the first one was closed. Unlike checking the fd
// number, this is not fooled by fd reuse.
func tunPair(t *testing.T) (tunFd int32, peer int) {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET|unix.SOCK_CLOEXEC|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatalf("socketpair: %v", err)
	}
	t.Cleanup(func() { _ = unix.Close(fds[1]) })
	return int32(fds[0]), fds[1]
}

// assertPeerClosed fails the test unless the other end of the pair has been
// closed: a read then returns EOF instead of EAGAIN.
func assertPeerClosed(t *testing.T, peer int) {
	t.Helper()
	var buf [1]byte
	n, err := unix.Read(peer, buf[:])
	if err != nil || n != 0 {
		t.Errorf("tun fd still open: read on peer = (%d, %v), want EOF", n, err)
	}
}

func TestStartClosesFdOnEveryPath(t *testing.T) {
	tests := []struct {
		name   string
		config string
		c      Controller
		s      EventSink
		want   error
	}{
		{"invalid config", `{"mtu":100}`, fakeController{}, fakeSink{}, engine.ErrInvalidConfig},
		{"malformed config", `{`, fakeController{}, fakeSink{}, engine.ErrInvalidConfig},
		{"nil controller", `{}`, nil, fakeSink{}, nil},
		{"nil sink", `{}`, fakeController{}, nil, nil},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			fd, peer := tunPair(t)
			err := Start(fd, tt.config, tt.c, tt.s)
			if err == nil {
				t.Fatal("Start returned nil, want an error")
			}
			if tt.want != nil && !errors.Is(err, tt.want) {
				t.Errorf("Start error = %v, want %v", err, tt.want)
			}
			assertPeerClosed(t, peer)
			if IsRunning() {
				t.Error("IsRunning() = true after a failed Start")
			}
		})
	}
}

// TestStartStopLifecycle runs the real engine on a socket pair standing in
// for the TUN.
func TestStartStopLifecycle(t *testing.T) {
	fd, peer := tunPair(t)
	if err := Start(fd, `{"mtu":1500,"logLevel":"warn","batchIntervalMs":500}`, fakeController{}, fakeSink{}); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if !IsRunning() {
		t.Fatal("IsRunning() = false after Start")
	}

	// A second Start fails and still closes the fd it was given.
	fd2, peer2 := tunPair(t)
	if err := Start(fd2, "", fakeController{}, fakeSink{}); err == nil {
		t.Error("second Start succeeded, want already running")
	}
	assertPeerClosed(t, peer2)
	if !IsRunning() {
		t.Fatal("the failed second Start stopped the running engine")
	}

	var stats map[string]json.RawMessage
	if err := json.Unmarshal([]byte(Stats()), &stats); err != nil {
		t.Fatalf("Stats: %v", err)
	}
	// 11 keys of api.1, 6 added in M1-P2 (dialErrorsBy is an object), 3
	// in M1-P3, 6 in M1-P5a, 5 in M1-P5c (dotState a string), 1 in M1-P6
	// (geo, an object), 4 in M1-P5b.
	if len(stats) != 36 {
		t.Errorf("Stats has %d keys, want 36", len(stats))
	}
	if g := string(stats["goroutines"]); g == "0" || g == "" {
		t.Errorf("goroutines = %q while running, want > 0", g)
	}
	if err := OnNetworkChanged(); err != nil {
		t.Errorf("OnNetworkChanged = %v", err)
	}

	if err := Stop(); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	if IsRunning() {
		t.Error("IsRunning() = true after Stop")
	}
	assertPeerClosed(t, peer)
	if err := Stop(); err != nil {
		t.Errorf("second Stop = %v", err)
	}
}

func TestStartRejectsNegativeFd(t *testing.T) {
	if err := Start(-1, "", fakeController{}, fakeSink{}); err == nil {
		t.Error("Start(-1) returned nil, want an error")
	}
}

func TestStopIsIdempotent(t *testing.T) {
	for i := range 3 {
		if err := Stop(); err != nil {
			t.Fatalf("Stop() call %d = %v", i+1, err)
		}
	}
	if IsRunning() {
		t.Error("IsRunning() = true after Stop")
	}
}

func TestOnNetworkChangedWhenStopped(t *testing.T) {
	if err := OnNetworkChanged(); err != nil {
		t.Errorf("OnNetworkChanged() = %v, want nil when not running", err)
	}
}

func TestStatsIsValidJSON(t *testing.T) {
	var got map[string]json.RawMessage
	if err := json.Unmarshal([]byte(Stats()), &got); err != nil {
		t.Fatalf("Stats() is not valid JSON: %v", err)
	}
	for _, k := range []string{"uptimeMs", "protectErrors", "nonUnicastDropped", "dialErrorsBy", "goHeapBytes",
		"flowsOpened", "uidUnknown", "eventsDropped"} {
		if _, ok := got[k]; !ok {
			t.Errorf("Stats() is missing key %q", k)
		}
	}
	// Stopped: every counter is zero, runtime metrics included.
	if string(got["goroutines"]) != "0" || string(got["goHeapBytes"]) != "0" {
		t.Errorf("runtime metrics while stopped = %s/%s, want 0", got["goroutines"], got["goHeapBytes"])
	}
}

// recordingController checks the conversion of OwnerUID arguments.
type recordingController struct {
	fakeController
	got []any
}

func (c *recordingController) OwnerUID(proto int32, srcIP string, srcPort int32, dstIP string, dstPort int32) int32 {
	c.got = []any{proto, srcIP, srcPort, dstIP, dstPort}
	return 10234
}

func TestControllerOwnerUIDConversion(t *testing.T) {
	rc := &recordingController{}
	a := controller{rc}
	uid := a.OwnerUID(17, netip.MustParseAddrPort("[fd00:6877::1]:40122"), netip.MustParseAddrPort("203.0.113.53:443"))
	if uid != 10234 {
		t.Errorf("uid = %d", uid)
	}
	want := []any{int32(17), "fd00:6877::1", int32(40122), "203.0.113.53", int32(443)}
	for i := range want {
		if rc.got[i] != want[i] {
			t.Errorf("argument %d = %v, want %v", i, rc.got[i], want[i])
		}
	}
}

func TestUpdateConfig(t *testing.T) {
	// Stopped: a no-op, even with an invalid value.
	if err := UpdateConfig(`{"flowUpdateIntervalMs": 1}`); err != nil {
		t.Errorf("UpdateConfig while stopped = %v, want nil", err)
	}
	fd, _ := tunPair(t)
	if err := Start(fd, `{"fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1"]}`, fakeController{}, fakeSink{}); err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer func() { _ = Stop() }()
	if err := UpdateConfig(`{"dnsServers": ["192.0.2.2", "fe80::1%wlan0"], "flowUpdateIntervalMs": 1000}`); err != nil {
		t.Errorf("UpdateConfig = %v", err)
	}
	if err := UpdateConfig(`{"dnsServers": ["not an ip"]}`); !errors.Is(err, engine.ErrInvalidConfig) {
		t.Errorf("invalid UpdateConfig = %v, want ErrInvalidConfig", err)
	}
	if got := current.Load().Config(); len(got.DNSServers) != 2 || got.FlowUpdateIntervalMs != 1000 {
		t.Errorf("config = %+v", got)
	}
}

func TestStartRejectsInvalidAPI2Keys(t *testing.T) {
	for _, cfg := range []string{`{"fakeDns": "fd00::2"}`, `{"dnsServers": ["x"]}`, `{"flowUpdateIntervalMs": 100}`} {
		fd, peer := tunPair(t)
		if err := Start(fd, cfg, fakeController{}, fakeSink{}); !errors.Is(err, engine.ErrInvalidConfig) {
			t.Errorf("Start(%s) = %v, want ErrInvalidConfig", cfg, err)
		}
		assertPeerClosed(t, peer)
	}
}

// TestGeo: LoadGeoDB and LookupGeo on the process registry, independent
// of Start and Stop, with synthetic databases.
func TestGeo(t *testing.T) {
	t.Cleanup(func() {
		_, _ = LoadGeoDB("country", "")
		_, _ = LoadGeoDB("asn", "")
	})
	country := mmdbfix.Write(t, "DBIP-Country-Lite", 6,
		mmdbfix.Entry{CIDR: "11.0.0.0/8", Data: mmdbfix.Country("XA")})
	asn := mmdbfix.Write(t, "DBIP-ASN-Lite (compat=GeoLite2-ASN)", 6,
		mmdbfix.Entry{CIDR: "11.0.0.0/8", Data: mmdbfix.ASN(4200000001, "Synthetic Org A")})

	meta, err := LoadGeoDB("country", country)
	if want := `{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}`; err != nil || meta != want {
		t.Errorf("LoadGeoDB(country) = %s, %v; want %s", meta, err, want)
	}
	if _, err := LoadGeoDB("asn", asn); err != nil {
		t.Errorf("LoadGeoDB(asn) = %v", err)
	}
	for _, c := range [][2]string{{"asn", country}, {"city", country}, {"country", "/nonexistent.mmdb"}} {
		if meta, err := LoadGeoDB(c[0], c[1]); err == nil || meta != "" {
			t.Errorf("LoadGeoDB(%s, %s) = (%q, %v), want an error", c[0], c[1], meta, err)
		}
	}

	want := `[{"ip":"11.1.2.3","cc":"XA","asn":4200000001,"org":"Synthetic Org A","acc":"country"},{"ip":"10.0.0.1","acc":"none"}]`
	if got := LookupGeo(`["11.1.2.3", "10.0.0.1", "bogus"]`); got != want {
		t.Errorf("LookupGeo = %s, want %s", got, want)
	}
	for _, in := range []string{"", "{", `[1]`, `"11.1.2.3"`} {
		if got := LookupGeo(in); got != "[]" {
			t.Errorf("LookupGeo(%q) = %s, want []", in, got)
		}
	}

	// Stats reports the databases even while the engine is stopped.
	if IsRunning() {
		t.Fatal("engine running")
	}
	var stats struct {
		Geo struct{ Country, ASN bool } `json:"geo"`
	}
	if err := json.Unmarshal([]byte(Stats()), &stats); err != nil || !stats.Geo.Country || !stats.Geo.ASN {
		t.Errorf("Stats().geo = %+v, %v; want both loaded", stats.Geo, err)
	}
	if meta, err := LoadGeoDB("asn", ""); err != nil || meta != `{"kind":"asn"}` {
		t.Errorf("unload = %s, %v", meta, err)
	}
	if err := json.Unmarshal([]byte(Stats()), &stats); err != nil || !stats.Geo.Country || stats.Geo.ASN {
		t.Errorf("Stats().geo after unload = %+v, %v", stats.Geo, err)
	}
}
