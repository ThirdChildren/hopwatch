// SPDX-License-Identifier: GPL-3.0-or-later

// Package upstream opens the outbound connections that carry the traffic of
// the apps. It is the only package of the engine allowed to create sockets
// that leave the phone (see nodial_test.go): every such socket must be
// excluded from the VPN with Controller.Protect before connect(), or the
// engine would route its own traffic back into the TUN.
package upstream

import (
	"context"
	"errors"
	"net"
	"net/netip"
)

// ErrProtect is wrapped by the errors returned by a Dialer when the platform
// refused to protect the socket. No connect() was issued in that case.
var ErrProtect = errors.New("socket protection failed")

// Dialer opens upstream connections on behalf of the apps.
//
// Implementations must be safe for concurrent use. The returned TCP
// connections should implement CloseWrite (half-close) and, when possible,
// SetLinger (used to reset the upstream side when the app resets).
type Dialer interface {
	// DialTCP connects to dst. It honours ctx for cancellation and deadline.
	DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error)
	// DialUDP returns a connected UDP socket towards dst.
	DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error)
}
