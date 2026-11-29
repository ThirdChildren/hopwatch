// Counter-proof of ADR-047: a system call number the guard cannot verify
// is rejected (it could be SYS_SOCKET).
package fake

import (
	"syscall"

	other "golang.org/x/sys/cpu"
	"golang.org/x/sys/unix"
)

const sock = unix.SYS_SOCKET

func nonconst(nr uintptr) {
	// A variable.
	_, _, _ = unix.Syscall(nr, 2, 1, 0)
	// A literal (198 is SYS_SOCKET on arm64).
	_, _, _ = unix.Syscall6(198, 2, 1, 0, 0, 0, 0)
	// A parenthesised constant.
	_, _, _ = syscall.RawSyscall((syscall.SYS_SOCKET), 2, 1, 0)
	// A conversion.
	_, _, _ = unix.Syscall(uintptr(unix.SYS_SOCKET), 2, 1, 0)
	// A local constant.
	_, _, _ = syscall.Syscall(sock, 2, 1, 0)
	// A selector of another package.
	_, _, _ = unix.RawSyscall6(other.SYS_X, 2, 1, 0, 0, 0, 0)
}
