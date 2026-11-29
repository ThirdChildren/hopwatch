// Counter-proof of ADR-047: raw system calls that create or use sockets.
package fake

import (
	"syscall"

	"golang.org/x/sys/unix"
)

func sysnum() {
	_, _, _ = unix.Syscall(unix.SYS_SOCKET, 2, 1, 0)
	_, _, _ = unix.Syscall6(unix.SYS_SOCKETPAIR, 1, 1, 0, 0, 0, 0)
	_, _, _ = syscall.RawSyscall(syscall.SYS_CONNECT, 3, 0, 16)
	_, _, _ = syscall.RawSyscall6(syscall.SYS_SENDTO, 3, 0, 0, 0, 0, 0)
	_, _, _ = syscall.Syscall(syscall.SYS_SENDMSG, 3, 0, 0)
	_, _, _ = unix.RawSyscall6(unix.SYS_SENDMMSG, 3, 0, 0, 0, 0, 0)
}
