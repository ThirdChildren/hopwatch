// Counter-proof of ADR-047: unix wrappers that send on a socket.
package fake

import "golang.org/x/sys/unix"

func send(fd int) {
	_, _ = unix.Sendmmsg(fd, nil, 0)
	_, _ = unix.SendmsgBuffers(fd, nil, nil, nil, 0)
}
