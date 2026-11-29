// Near misses that the guard must accept outside internal/upstream: types,
// parsers and constants of the same packages, TLS on a connection that
// came from upstream.Dialer, and raw system calls that are not about
// sockets. The words go:linkname inside a sentence are not a directive.
package fake

import (
	"crypto/tls"
	"net"
	"net/netip"
	"net/textproto"
	"net/url"
	"os"
	"syscall"

	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/sys/unix"
)

func clean(conn net.Conn) {
	_ = tls.Client(conn, &tls.Config{ServerName: "dns.example"})
	_ = net.ParseIP("192.0.2.1")
	_ = net.IPv4(192, 0, 2, 1)
	_ = &net.TCPAddr{}
	_ = netip.MustParseAddr("2001:db8::1")
	_, _ = url.Parse("https://example.org/")
	_ = textproto.MIMEHeader{}
	_, _ = os.Open("/proc/self/stat")
	var p dnsmessage.Parser
	_, _ = p.Start(nil)
	_, _, _ = unix.Syscall(unix.SYS_GETPID, 0, 0, 0)
	_, _, _ = syscall.RawSyscall(syscall.SYS_GETTID, 0, 0, 0)
	_ = unix.Close(3)
	_, _ = unix.Poll(nil, 0)
	_ = unix.SOCK_STREAM + unix.AF_INET
	_ = syscall.ECONNREFUSED
}
