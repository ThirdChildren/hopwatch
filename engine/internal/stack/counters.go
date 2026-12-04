// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"net/netip"
	"os"
	"sync/atomic"
	"syscall"

	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// Counters are the forwarding counters exported by engine.Stats. All fields
// are updated atomically and may be read at any time.
type Counters struct {
	TCPActive atomic.Int64
	UDPActive atomic.Int64
	TCPOpened atomic.Int64
	UDPOpened atomic.Int64
	// BytesUp counts payload bytes from the apps to the upstream, BytesDown
	// the other way. Protocol headers are not included.
	BytesUp   atomic.Int64
	BytesDown atomic.Int64
	// DialErrors counts upstream dials that failed for a reason other than
	// socket protection.
	DialErrors atomic.Int64
	// DialErrorsV4 and DialErrorsV6 split DialErrors by the IP version of
	// the packets of the app (an IPv4-mapped IPv6 destination counts as
	// IPv6); they always add up to DialErrors.
	DialErrorsV4 atomic.Int64
	DialErrorsV6 atomic.Int64
	// DialErrorsBy splits DialErrors by cause (classifyDialError), indexed
	// by DialErrorClass; the classes always add up to DialErrors.
	DialErrorsBy [NumDialErrorClasses]atomic.Int64
	// ProtectErrors counts sockets the platform refused to protect; the flow
	// was aborted before connect().
	ProtectErrors atomic.Int64
	// UDPDropped counts new UDP associations refused because the limit was
	// reached.
	UDPDropped atomic.Int64
	// NonUnicastDropped counts inbound packets to multicast, broadcast or
	// unspecified destinations.
	NonUnicastDropped atomic.Int64
	// UDPFailedDropped counts the datagrams dropped without a dial
	// because the last dial of their 5-tuple failed and its retry time has
	// not come yet (udpneg.go).
	UDPFailedDropped atomic.Int64
	// DNSRejected counts the TCP connections reset and the UDP datagrams
	// dropped because they were sent to the fake DNS on a port other than
	// 53 (853 included, ADR-039), and the TCP connections to port 53 reset
	// beyond MaxDNSTCPSessions.
	DNSRejected atomic.Int64
	// NetworkChanges counts the upstream resets done for a change of the
	// underlying network (Stack.ResetUpstream while running).
	NetworkChanges atomic.Int64
}

// DialErrorClass is the cause of a failed upstream dial, as reported in
// Stats.dialErrorsBy.
type DialErrorClass int

// Dial error classes. The order is the index in Counters.DialErrorsBy.
const (
	// DialRefused: ECONNREFUSED (TCP RST from the destination).
	DialRefused DialErrorClass = iota
	// DialTimeout: ETIMEDOUT or the dial deadline expired.
	DialTimeout
	// DialUnreachable: ENETUNREACH or EHOSTUNREACH (no route, e.g. IPv6 on
	// an IPv4-only network).
	DialUnreachable
	// DialPermission: EPERM or EACCES (GrapheneOS Network permission
	// revoked, ACCESS_LOCAL_NETWORK missing, firewall).
	DialPermission
	// DialOther: anything else, cancellations included (network change,
	// engine stop).
	DialOther

	// NumDialErrorClasses is the number of classes.
	NumDialErrorClasses
)

// String returns the key of the class in Stats.dialErrorsBy.
func (c DialErrorClass) String() string {
	switch c {
	case DialRefused:
		return "refused"
	case DialTimeout:
		return "timeout"
	case DialUnreachable:
		return "unreachable"
	case DialPermission:
		return "permission"
	default:
		return "other"
	}
}

// classifyDialError maps a dial error (possibly wrapped, e.g. in a
// *net.OpError) to its class. A dial that hits its context deadline
// returns an error matching context.DeadlineExceeded; deadlines on the
// socket itself match os.ErrDeadlineExceeded.
func classifyDialError(err error) DialErrorClass {
	switch {
	case errors.Is(err, syscall.ECONNREFUSED):
		return DialRefused
	case errors.Is(err, syscall.ETIMEDOUT),
		errors.Is(err, os.ErrDeadlineExceeded),
		errors.Is(err, context.DeadlineExceeded):
		return DialTimeout
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		return DialUnreachable
	case errors.Is(err, syscall.EPERM), errors.Is(err, syscall.EACCES):
		return DialPermission
	default:
		return DialOther
	}
}

// CountDialError counts a failed upstream dial towards dst: protection
// failures in ProtectErrors, everything else in DialErrors by family and
// class. The forwarders call it for the flows; the fake DNS relay for its
// own sockets.
func (c *Counters) CountDialError(dst netip.AddrPort, err error) {
	if errors.Is(err, upstream.ErrProtect) {
		c.ProtectErrors.Add(1)
		return
	}
	c.addDialError(dst, err)
}

// addDialError counts a failed dial (other than a protection failure)
// towards dst.
func (c *Counters) addDialError(dst netip.AddrPort, err error) {
	c.DialErrors.Add(1)
	if dst.Addr().Is4() {
		c.DialErrorsV4.Add(1)
	} else {
		c.DialErrorsV6.Add(1)
	}
	c.DialErrorsBy[classifyDialError(err)].Add(1)
}
