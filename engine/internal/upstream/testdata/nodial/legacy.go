// Counter-proof of the ADR-028 rules (never compiled). Each line of
// legacy() must be reported by the guard in nodial_test.go.
package fake

import (
	"net"
	"syscall"

	"golang.org/x/sys/unix"
)

func legacy() {
	_, _ = net.Dial("tcp", "192.0.2.1:443")
	_, _ = net.Listen("tcp", ":0")
	var d net.Dialer
	var lc net.ListenConfig
	_, _ = net.ListenPacket("udp", ":0")
	_, _ = net.FileConn(nil)
	r := &net.Resolver{}
	_ = net.DefaultResolver
	_, _ = net.LookupHost("example.org")
	_, _ = net.LookupIP("example.org")
	fd, _ := syscall.Socket(2, 1, 0)
	_ = syscall.Connect(fd, nil)
	_ = unix.Sendto(fd, nil, 0, nil)
	_ = unix.Sendmsg(fd, nil, nil, nil, 0)
	_, _ = unix.SendmsgN(fd, nil, nil, nil, 0)
	_, _ = syscall.Socketpair(1, 1, 0)
	_, _, _ = d, lc, r
}
