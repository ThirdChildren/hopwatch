// Counter-proof of ADR-047: dot-imports hide the package of an identifier
// (Dial instead of net.Dial).
package fake

import (
	. "crypto/tls"
	. "net"
	. "syscall"

	. "golang.org/x/sys/unix"
)

func dot() {
	_, _ = Dial("tcp", "192.0.2.1:443")
}
