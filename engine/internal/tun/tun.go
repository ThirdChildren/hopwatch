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

// ReadEnd describes why the read loop of the TUN ended. The error gVisor
// reports is lossy (most errnos, end of file and a requested stop all
// become "endpoint is in invalid state"), so New also looks at the fd once
// the loop has ended: Cause and Errno come from that check.
type ReadEnd struct {
	// Cause is the class of the condition found on the fd:
	//   - CauseNone: the fd is healthy, the loop was stopped (detach);
	//   - CauseEOF: end of file or hang-up (the peer went away);
	//   - CauseIO: EIO;
	//   - CauseBadFD: EBADF, EBADFD or an invalid fd (POLLNVAL), as a TUN
	//     detached from its interface reports;
	//   - CauseOther: any other errno (see Errno).
	Cause string
	// Errno is the error returned by the check, 0 if none.
	Errno unix.Errno
	// Err is the error reported by the gVisor dispatcher (may be nil).
	Err tcpip.Error
}

// Causes of ReadEnd.
const (
	CauseNone  = "none"
	CauseEOF   = "eof"
	CauseIO    = "io"
	CauseBadFD = "badfd"
	CauseOther = "other"
)

// New takes ownership of fd and returns a Device reading and writing raw IP
// packets (no Ethernet header, readv dispatcher, no GSO) with the given MTU.
// onClosed, if not nil, is called once from the dispatcher goroutine when
// the read loop ends: after a read error, or when the endpoint is detached
// from its stack. It must not block or call into the stack.
//
// On error fd has already been closed.
func New(fd int, mtu uint32, onClosed func(ReadEnd)) (*Device, error) {
	if fd < 0 {
		return nil, errors.New("tun: invalid fd")
	}
	if mtu == 0 {
		_ = unix.Close(fd)
		return nil, errors.New("tun: zero mtu")
	}
	d := &Device{fd: fd}
	var closed func(tcpip.Error)
	if onClosed != nil {
		closed = func(err tcpip.Error) {
			end := d.probe()
			end.Err = err
			onClosed(end)
		}
	}
	link, err := fdbased.New(&fdbased.Options{
		FDs:                []int{fd},
		MTU:                mtu,
		EthernetHeader:     false,
		PacketDispatchMode: fdbased.Readv,
		ClosedFunc:         closed,
		// One processor goroutine is plenty for a phone; more would only
		// spread the packets of different flows over several threads.
		ProcessorsPerChannel: 1,
	})
	if err != nil {
		_ = unix.Close(fd)
		return nil, fmt.Errorf("tun: fdbased: %w", err)
	}
	d.link = link
	return d, nil
}

// probe checks the fd after the read loop has ended (the dispatcher no
// longer reads it, and Close waits for the detach, so the fd is still
// ours). It polls without waiting; only if the fd reports an error or a
// hang-up does it read once, to get the errno. A healthy fd is never read,
// so no packet is consumed during a normal stop.
func (d *Device) probe() ReadEnd {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.fd < 0 {
		return ReadEnd{Cause: CauseBadFD, Errno: unix.EBADF}
	}
	return probeFd(d.fd)
}

func probeFd(fd int) ReadEnd {
	pfd := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN}}
	n, err := unix.Poll(pfd, 0)
	if err != nil {
		return readEnd(err)
	}
	re := pfd[0].Revents
	switch {
	case n == 0:
		return ReadEnd{Cause: CauseNone}
	case re&unix.POLLNVAL != 0:
		return ReadEnd{Cause: CauseBadFD, Errno: unix.EBADF}
	case re&(unix.POLLERR|unix.POLLHUP) == 0:
		return ReadEnd{Cause: CauseNone} // only POLLIN: packets waiting
	}
	var buf [64]byte
	m, err := unix.Read(fd, buf[:])
	switch {
	case err != nil:
		return readEnd(err)
	case m == 0 || re&unix.POLLHUP != 0:
		return ReadEnd{Cause: CauseEOF}
	default:
		return ReadEnd{Cause: CauseOther}
	}
}

// readEnd classifies an error from poll or read.
func readEnd(err error) ReadEnd {
	var errno unix.Errno
	if !errors.As(err, &errno) {
		return ReadEnd{Cause: CauseOther}
	}
	end := ReadEnd{Errno: errno}
	switch errno {
	case unix.EAGAIN, unix.EINTR:
		end.Cause = CauseNone
	case unix.EIO:
		end.Cause = CauseIO
	case unix.EBADF, unix.EBADFD:
		end.Cause = CauseBadFD
	default:
		end.Cause = CauseOther
	}
	return end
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
