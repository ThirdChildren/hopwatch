// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"encoding/json"
	"errors"
	"testing"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"

	"github.com/ThirdChildren/hopwatch/engine/internal/engine"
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
	// 11 keys of api.1, 6 added in M1-P2 (dialErrorsBy is an object).
	if len(stats) != 17 {
		t.Errorf("Stats has %d keys, want 17", len(stats))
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
	for _, k := range []string{"uptimeMs", "protectErrors", "nonUnicastDropped", "dialErrorsBy", "goHeapBytes"} {
		if _, ok := got[k]; !ok {
			t.Errorf("Stats() is missing key %q", k)
		}
	}
	// Stopped: every counter is zero, runtime metrics included.
	if string(got["goroutines"]) != "0" || string(got["goHeapBytes"]) != "0" {
		t.Errorf("runtime metrics while stopped = %s/%s, want 0", got["goroutines"], got["goHeapBytes"])
	}
}
