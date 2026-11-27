// SPDX-License-Identifier: GPL-3.0-or-later

package upstream

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"syscall"
	"time"
)

// ProtectFunc excludes the socket fd from the VPN (VpnService.protect). It
// returns false if the platform refused.
type ProtectFunc func(fd int) bool

// TCP keepalive on the upstream sockets. Go's default (15 s) would wake the
// radio for every idle connection; these values match the Linux defaults
// for the interval and probe count with a 5 minute idle time, short enough
// to keep CGNAT mappings alive (docs/plans/M0.md §P5).
const (
	KeepAliveIdle     = 5 * time.Minute
	KeepAliveInterval = 75 * time.Second
	KeepAliveCount    = 3
)

// DirectDialer dials straight on the underlying network, protecting every
// socket before connect().
type DirectDialer struct {
	tcp net.Dialer
	udp net.Dialer
}

// NewDirect returns a DirectDialer that calls protect on every socket it
// creates, after socket() and before connect(). protect must not be nil.
func NewDirect(protect ProtectFunc) *DirectDialer {
	control := func(_, _ string, c syscall.RawConn) error {
		var ok bool
		if err := c.Control(func(fd uintptr) { ok = protect(int(fd)) }); err != nil {
			return fmt.Errorf("protect: %w", err)
		}
		if !ok {
			return ErrProtect
		}
		return nil
	}
	return &DirectDialer{
		tcp: net.Dialer{
			Control: control,
			KeepAliveConfig: net.KeepAliveConfig{
				Enable:   true,
				Idle:     KeepAliveIdle,
				Interval: KeepAliveInterval,
				Count:    KeepAliveCount,
			},
		},
		udp: net.Dialer{Control: control},
	}
}

// DialTCP implements Dialer.
func (d *DirectDialer) DialTCP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	c, err := d.tcp.DialContext(ctx, network("tcp", dst), dst.String())
	if err != nil {
		return nil, fmt.Errorf("dial tcp: %w", err)
	}
	return c, nil
}

// DialUDP implements Dialer.
func (d *DirectDialer) DialUDP(ctx context.Context, dst netip.AddrPort) (net.Conn, error) {
	c, err := d.udp.DialContext(ctx, network("udp", dst), dst.String())
	if err != nil {
		return nil, fmt.Errorf("dial udp: %w", err)
	}
	return c, nil
}

// network picks the address family explicitly, so that an IPv4 destination
// never ends up on a dual-stack IPv6 socket.
func network(proto string, dst netip.AddrPort) string {
	if dst.Addr().Is4() {
		return proto + "4"
	}
	return proto + "6"
}
