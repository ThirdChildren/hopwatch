// SPDX-License-Identifier: GPL-3.0-or-later

package tun

import (
	"bytes"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"go.uber.org/goleak"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}

// pair returns a blocking SOCK_SEQPACKET socket pair standing in for the TUN
// device: one datagram per IP packet, like a real TUN fd.
func pair(t *testing.T) (tunFd, peer int) {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatalf("socketpair: %v", err)
	}
	t.Cleanup(func() { _ = unix.Close(fds[1]) })
	return fds[0], fds[1]
}

// assertClosed checks that the other end of the pair sees the fd closed.
func assertClosed(t *testing.T, peer int) {
	t.Helper()
	if err := unix.SetNonblock(peer, true); err != nil {
		t.Fatal(err)
	}
	var b [1]byte
	if n, err := unix.Read(peer, b[:]); n != 0 || err != nil {
		t.Fatalf("tun fd still open: read on peer = (%d, %v), want EOF", n, err)
	}
}

type recorder struct {
	mu   sync.Mutex
	pkts [][]byte
	got  chan struct{}
}

func newRecorder() *recorder { return &recorder{got: make(chan struct{}, 16)} }

func (r *recorder) DeliverNetworkPacket(_ tcpip.NetworkProtocolNumber, pkt *stack.PacketBuffer) {
	b := pkt.ToBuffer()
	r.mu.Lock()
	r.pkts = append(r.pkts, b.Flatten())
	r.mu.Unlock()
	b.Release()
	r.got <- struct{}{}
}

func (*recorder) DeliverLinkPacket(tcpip.NetworkProtocolNumber, *stack.PacketBuffer) {}

// ipv4Packet returns a minimal valid IPv4 header with a payload.
func ipv4Packet(payload []byte) []byte {
	b := make([]byte, header.IPv4MinimumSize+len(payload))
	ip := header.IPv4(b)
	ip.Encode(&header.IPv4Fields{
		TotalLength: uint16(len(b)),
		TTL:         64,
		Protocol:    uint8(header.UDPProtocolNumber),
		SrcAddr:     tcpip.AddrFrom4([4]byte{10, 111, 222, 1}),
		DstAddr:     tcpip.AddrFrom4([4]byte{192, 0, 2, 1}),
	})
	ip.SetChecksum(^ip.CalculateChecksum())
	copy(b[header.IPv4MinimumSize:], payload)
	return b
}

// TestNewSetsNonBlocking confirms in code what docs/plans/M0.md §5 states:
// fdbased.New puts the fd in non-blocking mode, so the app needs no
// VpnService.Builder.setBlocking call.
func TestNewSetsNonBlocking(t *testing.T) {
	fd, peer := pair(t)
	flags, err := unix.FcntlInt(uintptr(fd), unix.F_GETFL, 0)
	if err != nil || flags&unix.O_NONBLOCK != 0 {
		t.Fatalf("precondition: fd flags %#x, err %v; want blocking", flags, err)
	}
	d, err := New(fd, 1500, nil)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	flags, err = unix.FcntlInt(uintptr(fd), unix.F_GETFL, 0)
	if err != nil || flags&unix.O_NONBLOCK == 0 {
		t.Errorf("after New: fd flags %#x, err %v; want O_NONBLOCK", flags, err)
	}
	d.LinkEndpoint().Close()
	if err := d.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	assertClosed(t, peer)
	if err := d.Close(); err != nil {
		t.Errorf("second Close = %v, want nil", err)
	}
}

func TestNewClosesFdOnError(t *testing.T) {
	fd, peer := pair(t)
	if _, err := New(fd, 0, nil); err == nil {
		t.Fatal("New with mtu 0 succeeded")
	}
	assertClosed(t, peer)
}

func TestReadWriteAndDetach(t *testing.T) {
	fd, peer := pair(t)
	closed := make(chan ReadEnd, 1)
	d, err := New(fd, 1500, func(end ReadEnd) { closed <- end })
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	link := d.LinkEndpoint()
	rec := newRecorder()
	link.Attach(rec)

	// Peer -> engine.
	in := ipv4Packet([]byte("hello"))
	if _, err := unix.Write(peer, in); err != nil {
		t.Fatalf("write: %v", err)
	}
	select {
	case <-rec.got:
	case <-time.After(2 * time.Second):
		t.Fatal("packet not dispatched")
	}
	rec.mu.Lock()
	if !bytes.Equal(rec.pkts[0], in) {
		t.Errorf("dispatched %x, want %x", rec.pkts[0], in)
	}
	rec.mu.Unlock()

	// Engine -> peer.
	out := ipv4Packet([]byte("world"))
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(out)})
	var pl stack.PacketBufferList
	pl.PushBack(pkt)
	if n, err := link.WritePackets(pl); n != 1 || err != nil {
		t.Fatalf("WritePackets = (%d, %v)", n, err)
	}
	pkt.DecRef()
	got := make([]byte, 2048)
	n, err := unix.Read(peer, got)
	if err != nil || !bytes.Equal(got[:n], out) {
		t.Fatalf("peer read (%x, %v), want %x", got[:n], err, out)
	}

	// Detaching stops the dispatcher (onClosed fires) before the fd is
	// closed; the fd is healthy, so the cause is "none".
	link.Attach(nil)
	select {
	case end := <-closed:
		if end.Cause != CauseNone || end.Errno != 0 {
			t.Errorf("onClosed on detach = %+v, want cause none", end)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("onClosed not called on detach")
	}
	link.Close()
	if err := d.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	assertClosed(t, peer)
}

// TestReadErrorCallsOnClosed simulates the TUN going away: the read loop
// ends and onClosed reports it, which the engine turns into a fatal
// engine_error.
func TestReadErrorCallsOnClosed(t *testing.T) {
	fd, peer := pair(t)
	closed := make(chan ReadEnd, 1)
	d, err := New(fd, 1500, func(end ReadEnd) { closed <- end })
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	link := d.LinkEndpoint()
	link.Attach(newRecorder())
	if err := unix.Shutdown(peer, unix.SHUT_RDWR); err != nil {
		t.Fatal(err)
	}
	select {
	case end := <-closed:
		if end.Err == nil {
			t.Error("onClosed without a gVisor error, want one")
		}
		if end.Cause != CauseEOF {
			t.Errorf("cause = %+v, want eof", end)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("onClosed not called after the peer went away")
	}
	link.Attach(nil)
	link.Close()
	if err := d.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

// TestDetachWithPendingPacketKeepsIt: the check after a stop never reads a
// healthy fd, even when a packet is waiting.
func TestDetachWithPendingPacketKeepsIt(t *testing.T) {
	fd, peer := pair(t)
	closed := make(chan ReadEnd, 1)
	d, err := New(fd, 1500, func(end ReadEnd) { closed <- end })
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	link := d.LinkEndpoint()
	link.Attach(newRecorder())
	link.Attach(nil)
	<-closed
	in := ipv4Packet([]byte("late"))
	if _, err := unix.Write(peer, in); err != nil {
		t.Fatal(err)
	}
	if end := probeFd(fd); end.Cause != CauseNone {
		t.Errorf("probe with a pending packet = %+v, want none", end)
	}
	got := make([]byte, 2048)
	if n, err := unix.Read(fd, got); err != nil || !bytes.Equal(got[:n], in) {
		t.Errorf("pending packet consumed by the probe: read (%x, %v)", got[:n], err)
	}
	link.Close()
	if err := d.Close(); err != nil {
		t.Fatal(err)
	}
	if end := d.probe(); end.Cause != CauseBadFD {
		t.Errorf("probe after Close = %+v, want badfd", end)
	}
}

// TestProbeClasses covers the classes the engine logs at the end of the
// read loop on real fds: an invalid fd and EIO (a pty master whose slave
// is closed, like a TUN whose interface went away).
func TestProbeClasses(t *testing.T) {
	if end := probeFd(1 << 20); end.Cause != CauseBadFD || end.Errno != unix.EBADF {
		t.Errorf("invalid fd: %+v, want badfd EBADF", end)
	}
	t.Run("eio", func(t *testing.T) {
		master, err := unix.Open("/dev/ptmx", unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC|unix.O_NONBLOCK, 0)
		if err != nil {
			t.Skipf("no /dev/ptmx: %v", err)
		}
		defer func() { _ = unix.Close(master) }()
		if err := unix.IoctlSetPointerInt(master, unix.TIOCSPTLCK, 0); err != nil {
			t.Skipf("unlockpt: %v", err)
		}
		n, err := unix.IoctlGetUint32(master, unix.TIOCGPTN)
		if err != nil {
			t.Skipf("ptsname: %v", err)
		}
		slave, err := unix.Open(fmt.Sprintf("/dev/pts/%d", n), unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
		if err != nil {
			t.Skipf("open pts: %v", err)
		}
		_ = unix.Close(slave)
		if end := probeFd(master); end.Cause != CauseIO || end.Errno != unix.EIO {
			t.Errorf("pty without slave: %+v, want io EIO", end)
		}
	})
}

func TestReadEndErrnoClasses(t *testing.T) {
	for _, tc := range []struct {
		err  error
		want string
	}{
		{unix.EAGAIN, CauseNone},
		{unix.EINTR, CauseNone},
		{unix.EIO, CauseIO},
		{unix.EBADF, CauseBadFD},
		{unix.EBADFD, CauseBadFD},
		{unix.ENOMEM, CauseOther},
		{fmt.Errorf("wrapped: %w", unix.EIO), CauseIO},
		{errors.New("not an errno"), CauseOther},
	} {
		if got := readEnd(tc.err); got.Cause != tc.want {
			t.Errorf("readEnd(%v) = %+v, want %s", tc.err, got, tc.want)
		}
	}
}
