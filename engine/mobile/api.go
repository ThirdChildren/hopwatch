// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"errors"
	"fmt"
	"sync"
	"sync/atomic"

	"golang.org/x/sys/unix"

	"github.com/ThirdChildren/hopwatch/engine/internal/engine"
)

// Controller is implemented by the Android VpnService.
type Controller interface {
	// Protect excludes the socket fd from the VPN (VpnService.protect). The
	// engine calls it on a Go goroutine before connect(). It returns false if
	// protection failed; the engine then aborts the connection (RST to the
	// app) and counts it in protectErrors.
	Protect(fd int32) bool
	// OwnerUID resolves the UID of the app owning a connection
	// (ConnectivityManager.getConnectionOwnerUid), using the 5-tuple as seen
	// by the app on the TUN. proto is 6 for TCP and 17 for UDP. It returns -1
	// if the owner is unknown. Not called by the engine in api.1.
	OwnerUID(proto int32, srcIP string, srcPort int32, dstIP string, dstPort int32) int32
}

// EventSink receives batched engine events.
type EventSink interface {
	// OnEvents delivers a JSON array of events (see the package
	// documentation). It is called on a Go goroutine; the implementation must
	// only enqueue the payload and return quickly.
	OnEvents(payload []byte)
}

// Start starts the engine on the TUN file descriptor tunFd with the JSON
// configuration configJSON, the platform Controller c and the event sink s.
//
// Start takes ownership of tunFd and always closes it, including when it
// returns an error. The fd may be blocking or non-blocking: the engine
// switches it to non-blocking mode itself (gVisor fdbased) and polls it, so
// the app does not need VpnService.Builder.setBlocking. Start does not
// block: it sets up the stack, starts the engine goroutines and returns. It
// returns an error if tunFd is negative, if the engine is already running,
// if c or s is nil, or if configJSON is invalid.
//
// configJSON keys used by api.1 (unknown keys are ignored, missing keys take
// the default):
//
//	{"mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500}
//
// mtu must be in [1280, 9000], logLevel one of debug, info, warn, error, and
// batchIntervalMs in [50, 10000].
//
// If the TUN fails later (read or write error), the engine emits a fatal
// engine_error event and stops by itself: IsRunning then returns false. The
// app still calls Stop (idempotent) from a background thread, never from the
// OnEvents callback.
func Start(tunFd int32, configJSON string, c Controller, s EventSink) error {
	if tunFd < 0 {
		return fmt.Errorf("start: invalid tun fd %d", tunFd)
	}
	fd := int(tunFd)
	mu.Lock()
	defer mu.Unlock()
	if old := current.Load(); old != nil {
		if old.Running() {
			_ = unix.Close(fd)
			return errors.New("start: engine already running")
		}
		// Stopped by a fatal error: finish its teardown before replacing it.
		_ = old.Stop()
		current.Store(nil)
	}
	if c == nil {
		_ = unix.Close(fd)
		return errors.New("start: nil Controller")
	}
	if s == nil {
		_ = unix.Close(fd)
		return errors.New("start: nil EventSink")
	}
	cfg, err := engine.ParseConfig(configJSON)
	if err != nil {
		_ = unix.Close(fd)
		return fmt.Errorf("start: %w", err)
	}
	e, err := engine.Start(cfg, fd, controller{c}, s) // owns fd from here
	if err != nil {
		return fmt.Errorf("start: %w", err)
	}
	current.Store(e)
	return nil
}

var (
	// mu serialises Start and Stop; current is read without it.
	mu      sync.Mutex
	current atomic.Pointer[engine.Engine]
)

// controller adapts the gomobile Controller (int32 fds) to the engine.
type controller struct{ c Controller }

func (a controller) Protect(fd int) bool { return a.c.Protect(int32(fd)) }

// Stop stops the engine. It is idempotent: calling it when the engine is not
// running returns nil. It blocks until every engine goroutine has exited (at
// most 3 s) and closes the upstream sockets and the TUN fd. It must not be
// called from the thread of a Controller or EventSink callback.
func Stop() error {
	mu.Lock()
	defer mu.Unlock()
	e := current.Load()
	if e == nil {
		return nil
	}
	err := e.Stop()
	current.Store(nil)
	if err != nil {
		return fmt.Errorf("stop: %w", err)
	}
	return nil
}

// IsRunning reports whether the engine has been started and is forwarding:
// false after Stop and after a fatal engine_error.
func IsRunning() bool {
	e := current.Load()
	return e != nil && e.Running()
}

// OnNetworkChanged must be called by the app when the default network
// changes. It closes every upstream connection (RST to TCP apps, UDP
// associations dropped) so that apps reconnect on the new network. It is a
// no-op returning nil when the engine is not running.
func OnNetworkChanged() error {
	if e := current.Load(); e != nil {
		e.NetworkChanged()
	}
	return nil
}

// Stats returns a JSON snapshot of the engine counters:
//
//	{"uptimeMs":120000,"tcpActive":12,"udpActive":3,"tcpOpened":456,
//	 "udpOpened":78,"bytesUp":1048576,"bytesDown":8388608,"dialErrors":4,
//	 "protectErrors":0,"udpDropped":0,"nonUnicastDropped":2,
//	 "dialErrorsV4":0,"dialErrorsV6":4,
//	 "dialErrorsBy":{"refused":0,"timeout":0,"unreachable":4,"permission":0,"other":0},
//	 "networkChanges":1,"goroutines":57,"goHeapBytes":7340032}
//
// dialErrors counts the failed upstream dials other than protection
// failures (protectErrors). dialErrorsV4 and dialErrorsV6 split them by IP
// version, dialErrorsBy by cause: refused (ECONNREFUSED), timeout
// (ETIMEDOUT or the dial deadline), unreachable (ENETUNREACH,
// EHOSTUNREACH), permission (EPERM, EACCES: GrapheneOS Network permission
// or ACCESS_LOCAL_NETWORK) and other (cancellations included); both splits
// add up to dialErrors. networkChanges counts the OnNetworkChanged calls
// made while running. goroutines and goHeapBytes (bytes of heap objects)
// describe the Go runtime of the process and come from runtime/metrics,
// which does not stop the world.
//
// All counters are zero when the engine is not running. Later API levels
// may add keys but never remove existing ones.
func Stats() string {
	e := current.Load()
	if e == nil || !e.Running() {
		return engine.Stats{}.JSON()
	}
	return e.Stats().JSON()
}
