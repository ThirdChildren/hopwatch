// Counter-proof of ADR-054: child processes, plugins and other
// connection helpers of the standard library.
package fake

import (
	_ "log/syslog"
	"net/textproto"
	"os"
	_ "os/exec"
	_ "plugin"
	"syscall"

	"golang.org/x/sys/unix"
)

func spawn() {
	_, _ = os.StartProcess("/system/bin/toybox", nil, nil)
	_, _ = syscall.ForkExec("/system/bin/toybox", nil, nil)
	_ = syscall.Exec("/system/bin/toybox", nil, nil)
	_ = unix.Exec("/system/bin/toybox", nil, nil)
	_, _ = textproto.Dial("tcp", "192.0.2.1:25")
}
