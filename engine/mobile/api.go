// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"errors"
	"fmt"
	"net/netip"
	"sync"
	"sync/atomic"

	"golang.org/x/sys/unix"

	"github.com/ThirdChildren/hopwatch/engine/internal/engine"
	"github.com/ThirdChildren/hopwatch/engine/internal/geo"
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
	// by the app on the TUN: srcIP/srcPort is the app side, dstIP/dstPort
	// the original destination. proto is 6 for TCP and 17 for UDP. It
	// returns -1 if the owner is unknown. Since api.2 the engine calls it
	// once per flow on a Go goroutine, never on the packet path (ADR-041):
	// for TCP in parallel with the upstream dial (the app handshake waits
	// for it, at most 2 s), for UDP before the dial.
	OwnerUID(proto int32, srcIP string, srcPort int32, dstIP string, dstPort int32) int32
}

// EventSink receives batched engine events.
type EventSink interface {
	// OnEvents delivers a JSON array of at most 1000 events (see the
	// package documentation). The engine calls it from a single dedicated
	// goroutine, never from the packet path. Since api.2 it may block when
	// the app is behind (backpressure): the engine keeps forwarding and
	// queues up to 8192 events, then drops new ones (eventsDropped). The
	// payload is not reused by the engine after the call returns.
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
// configJSON keys known to this engine (unknown keys are ignored; missing
// or null keys take the default):
//
//	{"mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500,
//	 "fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1", "fe80::1%wlan0"],
//	 "dnsUpstream": "dot", "dnsFallback": "none",
//	 "dotServer": {"name": "dns.quad9.net", "addrs": ["9.9.9.9", "2620:fe::fe"]},
//	 "flowUpdateIntervalMs": 5000, "echFronts": ["cover.example"]}
//
// mtu must be in [1280, 9000], logLevel one of debug, info, warn, error,
// batchIntervalMs in [50, 10000] and flowUpdateIntervalMs in [1000, 60000].
// fakeDns is a unicast IPv4 literal or "" (off, the default); dnsServers
// holds up to 8 unicast IP literals (IPv6 with an optional %zone), the DNS
// servers of the underlying network. dnsUpstream is "network" (default:
// the fake DNS relays the queries in clear text to dnsServers) or "dot"
// (DNS over TLS on port 853 to dotServer, with the certificate verified
// against dotServer.name and the system CAs of Android, never the user
// CAs). dotServer, required with "dot", has a host name of 1 to 253
// characters (letters, digits, hyphens; no trailing dot, no IP literal;
// case-insensitive) and 1 to 4 IP literals, never loopback nor, with
// fakeDns, fakeDns or an address of its /30. dnsFallback is "none"
// (default: a query that fails over DoT gets SERVFAIL, never clear text)
// or "network" (it goes in clear text to dnsServers). echFronts holds up
// to 1024 ECH public names learnt in the previous runs (more is an error):
// for the whole run they are known ECH fronts (echFront of the flows),
// like the curated table of the engine, also with fakeDns off; names that
// are not valid host names are ignored, the others taken in lower case.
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

func (a controller) OwnerUID(proto int, src, dst netip.AddrPort) int {
	return int(a.c.OwnerUID(int32(proto), src.Addr().String(), int32(src.Port()), dst.Addr().String(), int32(dst.Port())))
}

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
// associations dropped, DoT connections and dials closed, the DoT
// hold-down window ended) so that apps reconnect on the new network; the
// flows closed this way have reason "network_change". It is a no-op
// returning nil when the engine is not running.
func OnNetworkChanged() error {
	if e := current.Load(); e != nil {
		e.NetworkChanged()
	}
	return nil
}

// UpdateConfig changes the configuration of the running engine. It accepts
// only dnsServers, dnsUpstream, dotServer, dnsFallback and
// flowUpdateIntervalMs; other keys are ignored and a missing or null key
// keeps its current value. Validation is the same as in Start: an invalid
// value returns an error and leaves the configuration unchanged. A new
// flowUpdateIntervalMs applies from the next update period, new DNS
// settings from the next query of the fake DNS (a query cut off by
// OnNetworkChanged is sent again to the new servers); a change of
// dnsUpstream or dotServer closes the open DoT connections. The app calls
// it on every change of the underlying network, before OnNetworkChanged,
// and on every change of the DNS settings. It is a no-op returning nil
// when the engine is not running.
func UpdateConfig(configJSON string) error {
	e := current.Load()
	if e == nil || !e.Running() {
		return nil
	}
	if err := e.UpdateConfig(configJSON); err != nil {
		return fmt.Errorf("updateConfig: %w", err)
	}
	return nil
}

// LoadGeoDB loads the uncompressed MaxMind DB file at path as the "country"
// or "asn" database of the process (ADR-043) and returns its metadata:
//
//	{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}
//
// The databases belong to the process, not to an engine run: they stay
// loaded across Start and Stop, and the flows opened after the call get
// their geo from them. The database_type must contain "Country" (kind
// "country") or "ASN" (kind "asn"). A new database replaces the previous
// one of the same kind atomically; lookups in flight finish on the old
// one, which is unmapped afterwards. On error the previous database stays
// loaded. An empty path unloads the kind and returns {"kind":"<kind>"}.
//
// The file is memory-mapped: it must not be rewritten or truncated while
// loaded. Write a new version under a new name, call LoadGeoDB, then
// delete the old file. Call it from a background thread.
func LoadGeoDB(kind string, path string) (meta string, err error) {
	defer func() {
		if p := recover(); p != nil {
			meta, err = "", errors.New("loadGeoDB: internal error")
		}
	}()
	m, err := geo.Default().Load(kind, path)
	if err != nil {
		return "", fmt.Errorf("loadGeoDB: %w", err)
	}
	return m.JSON(), nil
}

// LookupGeo looks up a JSON array of at most 4096 IP strings in the loaded
// databases and returns a JSON array with one object per valid address, in
// input order (ADR-043):
//
//	[{"ip":"192.0.2.1","acc":"none"},
//	 {"ip":"<public address>","cc":"US","asn":64500,"org":"Example Org","acc":"country"}]
//
// "ip" is the input string unchanged; cc, asn and org are omitted when
// unknown; acc is "country" when the country is known and "none"
// otherwise. Private and special addresses are never looked up (acc
// "none"); with no database loaded a public address has "ip" only.
// Strings that are not IP addresses are skipped. Malformed input (not a
// JSON array of strings, more than 4096 elements, larger than 512 KiB)
// returns "[]". It does not need a running engine; call it from a
// background thread.
func LookupGeo(ipsJSON string) (out string) {
	defer func() {
		if p := recover(); p != nil {
			out = "[]"
		}
	}()
	return geo.Default().LookupJSON(ipsJSON)
}

// Stats returns a JSON snapshot of the engine counters:
//
//	{"uptimeMs":120000,"tcpActive":12,"udpActive":3,"tcpOpened":456,
//	 "udpOpened":78,"bytesUp":1048576,"bytesDown":8388608,"dialErrors":4,
//	 "protectErrors":0,"udpDropped":0,"nonUnicastDropped":2,
//	 "dialErrorsV4":0,"dialErrorsV6":4,
//	 "dialErrorsBy":{"refused":0,"timeout":0,"unreachable":4,"permission":0,"other":0},
//	 "networkChanges":1,"goroutines":57,"goHeapBytes":7340032,
//	 "flowsOpened":534,"uidUnknown":2,"eventsDropped":0,
//	 "dnsQueries":310,"dnsFailures":1,"dnsRejected":2,"echPublicNames":12,
//	 "udpFailedDropped":19,"udpNegEntries":1,
//	 "dotState":"ok","dotQueries":305,"dotFailures":0,"dotHandshakes":4,"dnsFallbacks":0,
//	 "dnsCacheEntries":2048,"dnsOverload":0,"dnsMalformed":0,"dnsPassive":3,
//	 "geo":{"country":true,"asn":true}}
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
// which does not stop the world. flowsOpened counts the flows reported with
// flow_open (failed dials included), uidUnknown those with UID -1 and
// eventsDropped the events discarded because the queue was full (it must
// stay 0). dnsQueries counts the queries received by the fake DNS,
// dnsFailures those answered with a SERVFAIL built by the engine,
// dnsRejected the TCP connections reset and UDP datagrams dropped towards
// the fake DNS on ports other than 53 (and the TCP connections to port 53
// beyond 64 at a time), echPublicNames the ECH public names learnt in
// this run from the answers of the fake DNS and from the observed ones (at
// most 1024; the curated table and echFronts are not counted).
// dnsCacheEntries is the size of the IP->name cache (at most 16384),
// dnsOverload the queries answered with SERVFAIL at once because 64 were
// in flight (a part of dnsFailures), dnsMalformed the DNS exchanges
// without a question that parses (queries to the fake DNS, relayed all
// the same, and responses that produce no dns event), each once, and
// dnsPassive the responses observed on the UDP/53 flows of the apps
// towards other servers. udpFailedDropped counts the UDP datagrams dropped
// without a new dial because the last dial of their 5-tuple failed (one
// dial_failed flow per 5-tuple, retried with a backoff from 1 s to 30 s),
// udpNegEntries the 5-tuples currently waiting for such a retry.
// dotState is the state of the DoT upstream: off (dnsUpstream network, or
// no fake DNS), idle (no connection open, no failure since the last
// success or since the resolver was set), ok (the last query got an
// answer, or a connection was established after a failure) or failing
// (the last query failed on every address; a query that ran out of time
// while a connection was being opened counts only if that fails too).
// dotQueries counts the queries forwarded over DoT, dotFailures those
// that failed on every address of the resolver (each also answered with
// SERVFAIL by the engine unless the fallback answered); the queries
// refused at once in the 20 s after a failure count in neither (they get
// SERVFAIL or the fallback like a failure). dotHandshakes counts the
// TLS handshakes completed and dnsFallbacks the queries sent in clear
// text after a DoT failure (dnsFallback network).
// geo tells which GeoIP databases are loaded (LoadGeoDB).
//
// All counters are zero and dotState is off when the engine is not
// running; geo still reflects the loaded databases. Later API levels
// may add keys but never remove existing ones.
func Stats() string {
	e := current.Load()
	if e == nil || !e.Running() {
		return engine.StoppedStats().JSON()
	}
	return e.Stats().JSON()
}
