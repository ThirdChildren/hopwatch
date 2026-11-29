// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"net/netip"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// toAddr converts a gVisor address to netip.Addr.
func toAddr(a tcpip.Address) netip.Addr {
	if a.Len() == 4 {
		return netip.AddrFrom4(a.As4())
	}
	return netip.AddrFrom16(a.As16())
}

// destination returns the address the app tried to reach. In the stack's
// view of a forwarded flow, "local" is the remote host and "remote" the app.
func destination(id stack.TransportEndpointID) netip.AddrPort {
	return netip.AddrPortFrom(toAddr(id.LocalAddress), id.LocalPort)
}

// source returns the app side of a forwarded flow, as seen on the TUN.
func source(id stack.TransportEndpointID) netip.AddrPort {
	return netip.AddrPortFrom(toAddr(id.RemoteAddress), id.RemotePort)
}
