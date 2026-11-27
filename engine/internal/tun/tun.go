// SPDX-License-Identifier: GPL-3.0-or-later

// Package tun wraps the TUN file descriptor received from the Android
// VpnService in a gVisor fdbased link endpoint.
//
// The package owns the file descriptor: New takes ownership (closing it on
// error) and Device.Close closes it. fdbased.New switches the fd to
// non-blocking mode itself and waits for packets with ppoll on the fd plus an
// eventfd used to stop it, so the app does not need
// VpnService.Builder.setBlocking (docs/plans/M0.md §5, "setBlocking").
package tun

import (
	"errors"
	"fmt"
	"sync"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/link/fdbased"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// Device is the TUN link endpoint and the owner of its file descriptor.
type Device struct {
	link stack.LinkEndpoint

	mu sync.Mutex
	fd int // -1 once closed
}

// New takes ownership of fd and returns a Device reading and writing raw IP
// packets (no Ethernet header, readv dispatcher, no GSO) with the given MTU.
// onClosed, if not nil, is called once from the dispatcher goroutine when
// the read loop ends: after a read error, or when the endpoint is detached
// from its stack. It must not block or call into the stack.
//
// On error fd has already been closed.
func New(fd int, mtu uint32, onClosed func(tcpip.Error)) (*Device, error) {
	if fd < 0 {
		return nil, errors.New("tun: invalid fd")
	}
	if mtu == 0 {
		_ = unix.Close(fd)
		return nil, errors.New("tun: zero mtu")
	}
	link, err := fdbased.New(&fdbased.Options{
		FDs:                []int{fd},
		MTU:                mtu,
		EthernetHeader:     false,
		PacketDispatchMode: fdbased.Readv,
		ClosedFunc:         onClosed,
		// One processor goroutine is plenty for a phone; more would only
		// spread the packets of different flows over several threads.
		ProcessorsPerChannel: 1,
	})
	if err != nil {
		_ = unix.Close(fd)
		return nil, fmt.Errorf("tun: fdbased: %w", err)
	}
	return &Device{link: link, fd: fd}, nil
}

// LinkEndpoint returns the gVisor link endpoint to attach to a NIC.
func (d *Device) LinkEndpoint() stack.LinkEndpoint { return d.link }

// Close closes the file descriptor. It is idempotent. Call it only after the
// link endpoint has been detached from its stack (stack.Destroy or
// RemoveNIC), so that no dispatcher is still reading the fd.
func (d *Device) Close() error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.fd < 0 {
		return nil
	}
	err := unix.Close(d.fd)
	d.fd = -1
	if err != nil {
		return fmt.Errorf("tun: close: %w", err)
	}
	return nil
}
