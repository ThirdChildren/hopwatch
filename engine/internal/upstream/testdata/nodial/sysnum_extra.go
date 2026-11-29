// Counter-proof of ADR-054: more raw system call entry points and
// numbers (socketcall on 32-bit kernels, io_uring), and entry points used
// as values (their number cannot be checked).
package fake

import (
	"syscall"

	"golang.org/x/sys/unix"
)

func extra() {
	_, _, _ = unix.Syscall(unix.SYS_SOCKETCALL, 1, 0, 0)
	_, _, _ = unix.Syscall(unix.SYS_IO_URING_SETUP, 8, 0, 0)
	_, _ = unix.SyscallNoError(unix.SYS_SOCKET, 2, 1, 0)
	_, _ = unix.RawSyscallNoError(unix.SYS_CONNECT, 3, 0, 16)
	_, _, _ = syscall.Syscall9(syscall.SYS_SENDMSG, 3, 0, 0, 0, 0, 0, 0, 0, 0)
	_, _, _ = syscall.AllThreadsSyscall(syscall.SYS_SOCKET, 2, 1, 0)
	f := unix.RawSyscall
	g := syscall.Syscall
	_, _ = f, g
}
