// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import "sync/atomic"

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
	// ProtectErrors counts sockets the platform refused to protect; the flow
	// was aborted before connect().
	ProtectErrors atomic.Int64
	// UDPDropped counts new UDP associations refused because the limit was
	// reached.
	UDPDropped atomic.Int64
	// NonUnicastDropped counts inbound packets to multicast, broadcast or
	// unspecified destinations.
	NonUnicastDropped atomic.Int64
}
