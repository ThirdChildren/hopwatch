// SPDX-License-Identifier: GPL-3.0-or-later

// Package stack sets up the gVisor netstack (IPv4/IPv6, TCP, UDP) and the
// TCP/UDP forwarders that hand every flow to an upstream dialer.
//
// The implementation lands in docs/plans/M0.md step P5.
package stack
