// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"syscall"
	"testing"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/upstream"
)

// opError wraps errno the way DirectDialer returns a failed connect().
func opError(errno syscall.Errno) error {
	return fmt.Errorf("dial tcp: %w", &net.OpError{Op: "dial", Net: "tcp4", Err: os.NewSyscallError("connect", errno)})
}

// realDialTimeout returns the error of a net.Dialer whose context deadline
// has passed: the dial gives up before creating a socket.
func realDialTimeout(t *testing.T) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), time.Nanosecond)
	defer cancel()
	<-ctx.Done()
	var d net.Dialer
	c, err := d.DialContext(ctx, "tcp4", "127.0.0.1:9")
	if err == nil {
		_ = c.Close()
		t.Fatal("dial with an expired context succeeded")
	}
	return fmt.Errorf("dial tcp: %w", err)
}

func TestClassifyDialError(t *testing.T) {
	for _, tc := range []struct {
		name string
		err  error
		want DialErrorClass
	}{
		{"ECONNREFUSED", opError(syscall.ECONNREFUSED), DialRefused},
		{"ETIMEDOUT", opError(syscall.ETIMEDOUT), DialTimeout},
		{"os.ErrDeadlineExceeded", fmt.Errorf("dial udp: %w", os.ErrDeadlineExceeded), DialTimeout},
		{"context deadline", realDialTimeout(t), DialTimeout},
		{"ENETUNREACH", opError(syscall.ENETUNREACH), DialUnreachable},
		{"EHOSTUNREACH", opError(syscall.EHOSTUNREACH), DialUnreachable},
		{"EPERM", opError(syscall.EPERM), DialPermission},
		{"EACCES", opError(syscall.EACCES), DialPermission},
		{"EADDRNOTAVAIL", opError(syscall.EADDRNOTAVAIL), DialOther},
		{"cancelled", fmt.Errorf("dial tcp: %w", context.Canceled), DialOther},
		{"plain", errors.New("boom"), DialOther},
	} {
		if got := classifyDialError(tc.err); got != tc.want {
			t.Errorf("%s: class %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestDialErrorClassNames(t *testing.T) {
	want := []string{"refused", "timeout", "unreachable", "permission", "other"}
	if int(NumDialErrorClasses) != len(want) {
		t.Fatalf("%d classes, want %d", NumDialErrorClasses, len(want))
	}
	for i, w := range want {
		if got := DialErrorClass(i).String(); got != w {
			t.Errorf("class %d = %q, want %q", i, got, w)
		}
	}
}

// portDialer fails every dial with the error mapped to the destination
// port (the stack sees it as the result of the upstream connect()).
type portDialer map[uint16]error

func (d portDialer) err(dst netip.AddrPort) error {
	if err, ok := d[dst.Port()]; ok {
		return err
	}
	return errors.New("unexpected port")
}

func (d portDialer) DialTCP(_ context.Context, dst netip.AddrPort) (net.Conn, error) {
	return nil, d.err(dst)
}

func (d portDialer) DialUDP(_ context.Context, dst netip.AddrPort) (net.Conn, error) {
	return nil, d.err(dst)
}

// TestDialErrorCounters drives failed TCP and UDP dials through the stack:
// each one is counted once in DialErrors, in its family and in its class;
// protection failures stay out of all three.
func TestDialErrorCounters(t *testing.T) {
	d := portDialer{
		1: opError(syscall.ECONNREFUSED),
		2: opError(syscall.ETIMEDOUT),
		3: realDialTimeout(t),
		4: opError(syscall.ENETUNREACH),
		5: opError(syscall.EHOSTUNREACH),
		6: opError(syscall.EPERM),
		7: opError(syscall.EACCES),
		8: opError(syscall.EADDRNOTAVAIL),
		9: fmt.Errorf("dial tcp: %w", upstream.ErrProtect),
	}
	e := newEnv(t, Config{Dialer: d})
	// TCP: ports 1-9 over IPv4, ports 4 and 6 over IPv6.
	var tcp []netip.AddrPort
	for p := uint16(1); p <= 9; p++ {
		tcp = append(tcp, netip.AddrPortFrom(remoteV4, p))
	}
	tcp = append(tcp, netip.AddrPortFrom(remoteV6, 4), netip.AddrPortFrom(remoteV6, 6))
	for _, dst := range tcp {
		if c, err := e.dialTCP(dst); err == nil {
			_ = c.Close()
			t.Fatalf("dial %v succeeded", dst)
		}
	}
	// UDP: port 6 (EPERM, as for a LAN destination without
	// ACCESS_LOCAL_NETWORK) over IPv6.
	u, err := e.app.DialUDP(netip.AddrPortFrom(remoteV6, 6))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = u.Close() }()
	if _, err := u.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "udp dial error", 2*time.Second, func() bool { return e.cnt.DialErrors.Load() == 11 })

	c := e.cnt
	for _, tc := range []struct {
		name      string
		got, want int64
	}{
		{"DialErrors", c.DialErrors.Load(), 11},
		{"DialErrorsV4", c.DialErrorsV4.Load(), 8},
		{"DialErrorsV6", c.DialErrorsV6.Load(), 3},
		{"ProtectErrors", c.ProtectErrors.Load(), 1},
	} {
		if tc.got != tc.want {
			t.Errorf("%s = %d, want %d", tc.name, tc.got, tc.want)
		}
	}
	want := [NumDialErrorClasses]int64{
		DialRefused:     1,
		DialTimeout:     2,
		DialUnreachable: 3, // ENETUNREACH v4 and v6, EHOSTUNREACH
		DialPermission:  4, // EPERM v4, EACCES v4, EPERM v6 over TCP and UDP
		DialOther:       1,
	}
	var sum int64
	for cl := range NumDialErrorClasses {
		got := c.DialErrorsBy[cl].Load()
		sum += got
		if got != want[cl] {
			t.Errorf("DialErrorsBy[%v] = %d, want %d", cl, got, want[cl])
		}
	}
	if sum != c.DialErrors.Load() {
		t.Errorf("classes add up to %d, DialErrors = %d", sum, c.DialErrors.Load())
	}
}

func TestNetworkChangesCounter(t *testing.T) {
	e := newEnv(t, Config{Dialer: portDialer{}})
	e.st.ResetUpstream()
	e.st.ResetUpstream()
	if got := e.cnt.NetworkChanges.Load(); got != 2 {
		t.Errorf("NetworkChanges = %d, want 2", got)
	}
	e.close()
	e.st.ResetUpstream() // closed: not a network change
	if got := e.cnt.NetworkChanges.Load(); got != 2 {
		t.Errorf("NetworkChanges after Close = %d, want 2", got)
	}
}
