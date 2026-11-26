// SPDX-License-Identifier: GPL-3.0-or-later

//go:build tools

package stack

// Keep the pinned gVisor pseudo-version (branch "go") in go.mod until the
// forwarders import it for real in step P5; delete this file then. The
// "tools" build tag keeps it out of every build while go mod tidy still sees
// the import. The pin was checked against golang.zx2c4.com/wireguard
// tun/netstack (ADR-017).
import _ "gvisor.dev/gvisor/pkg/tcpip/stack"
