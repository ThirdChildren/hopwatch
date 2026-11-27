// SPDX-License-Identifier: GPL-3.0-or-later

// Package stack sets up the gVisor netstack (IPv4/IPv6, TCP, UDP, ICMP) on a
// link endpoint and forwards every TCP connection and UDP association of the
// apps to an upstream.Dialer.
//
// Design (docs/plans/M0.md §P5, ADR-012, ADR-019, ADR-027):
//   - one NIC in promiscuous and spoofing mode, so the stack accepts packets
//     for every destination and answers from that destination;
//   - TCP is "dial-first": the upstream connection is opened before the
//     handshake with the app completes; on failure the app gets a RST;
//   - UDP uses one connected upstream socket per 5-tuple association;
//   - ICMP is not forwarded, and the stack never answers echo requests on
//     behalf of remote hosts;
//   - multicast and broadcast destinations are dropped at the link layer.
package stack
