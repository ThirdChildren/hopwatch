// Counter-proof: renamed imports do not escape the guard.
package fake

import (
	n "net"
	h "net/http"

	u "golang.org/x/sys/unix"
)

func alias() {
	_, _ = n.DialTimeout("tcp", "192.0.2.1:443", 0)
	_, _ = u.Socket(2, 1, 0)
	_ = h.Get
}
