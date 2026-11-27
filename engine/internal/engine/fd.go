// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import "golang.org/x/sys/unix"

func closeFd(fd int) error { return unix.Close(fd) }
