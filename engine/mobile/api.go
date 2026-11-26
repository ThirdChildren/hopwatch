// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"errors"
	"fmt"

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

// errNotImplemented is returned by Start until the forwarding engine lands
// (docs/plans/M0.md, step P5).
var errNotImplemented = errors.New("not implemented")

// Start starts the engine on the TUN file descriptor tunFd with the JSON
// configuration configJSON, the platform Controller c and the event sink s.
//
// Start takes ownership of tunFd and always closes it, including when it
// returns an error. It does not block: it sets up the stack, starts the
// engine goroutines and returns. It returns an error if the engine is
// already running, if c or s is nil, or if configJSON is invalid.
//
// configJSON keys used by api.1 (unknown keys are ignored, missing keys take
// the default):
//
//	{"mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500}
//
// mtu must be in [1280, 9000], logLevel one of debug, info, warn, error, and
// batchIntervalMs in [50, 10000].
//
// In this build Start is a stub: after validating its arguments it closes
// tunFd and returns a "not implemented" error.
func Start(tunFd int32, configJSON string, c Controller, s EventSink) (err error) {
	if tunFd < 0 {
		return fmt.Errorf("start: invalid tun fd %d", tunFd)
	}
	// Ownership of tunFd is ours from here on: close it on every path.
	defer func() {
		if cerr := unix.Close(int(tunFd)); cerr != nil && err == nil {
			err = fmt.Errorf("start: close tun fd: %w", cerr)
		}
	}()
	if c == nil {
		return errors.New("start: nil Controller")
	}
	if s == nil {
		return errors.New("start: nil EventSink")
	}
	if _, err := engine.ParseConfig(configJSON); err != nil {
		return fmt.Errorf("start: %w", err)
	}
	return fmt.Errorf("start: %w", errNotImplemented)
}

// Stop stops the engine. It is idempotent: calling it when the engine is not
// running returns nil. It blocks until every engine goroutine has exited (at
// most 3 s) and closes the upstream sockets and the TUN fd. It must not be
// called from the thread of a Controller or EventSink callback.
func Stop() error {
	return nil
}

// IsRunning reports whether the engine has been started and not yet stopped.
func IsRunning() bool {
	return false
}

// OnNetworkChanged must be called by the app when the default network
// changes. It closes every upstream connection (RST to TCP apps, UDP
// associations dropped) so that apps reconnect on the new network. It is a
// no-op returning nil when the engine is not running.
func OnNetworkChanged() error {
	return nil
}

// Stats returns a JSON snapshot of the engine counters:
//
//	{"uptimeMs":120000,"tcpActive":12,"udpActive":3,"tcpOpened":456,
//	 "udpOpened":78,"bytesUp":1048576,"bytesDown":8388608,"dialErrors":4,
//	 "protectErrors":0,"udpDropped":0,"nonUnicastDropped":2}
//
// All counters are zero when the engine is not running. Later API levels
// may add keys but never remove existing ones.
func Stats() string {
	return engine.Stats{}.JSON()
}
