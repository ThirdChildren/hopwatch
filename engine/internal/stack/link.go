// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"sync/atomic"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/nested"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// maxWriteFailures is the number of consecutive non-transient write errors
// on the link after which the TUN is considered gone (fatal tun_write).
const maxWriteFailures = 3

// filterLink sits between the TUN link endpoint and the stack. Inbound, it
// drops packets to non-unicast destinations before the stack sees them;
// outbound, it watches for write errors that mean the TUN is unusable.
type filterLink struct {
	nested.Endpoint

	counters     *Counters
	onWriteError func(tcpip.Error)

	writeFailures atomic.Int32
	writeFatal    atomic.Bool
}

var _ stack.LinkEndpoint = (*filterLink)(nil)
var _ stack.NetworkDispatcher = (*filterLink)(nil)

func newFilterLink(child stack.LinkEndpoint, c *Counters, onWriteError func(tcpip.Error)) *filterLink {
	f := &filterLink{counters: c, onWriteError: onWriteError}
	f.Endpoint.Init(child, f)
	return f
}

// detach stops inbound delivery and waits until the child's dispatcher has
// exited (fdbased.Attach(nil) waits for its read loop). It must be called
// without holding any gVisor stack lock: with a single fdbased processor
// the dispatcher delivers packets inline and may need the stack mutex. The
// later Attach(nil) done by the stack when it removes the NIC is a no-op.
func (f *filterLink) detach() {
	f.Endpoint.Attach(nil)
}

// DeliverNetworkPacket implements stack.NetworkDispatcher.
func (f *filterLink) DeliverNetworkPacket(protocol tcpip.NetworkProtocolNumber, pkt *stack.PacketBuffer) {
	if !unicastDestination(pkt) {
		f.counters.NonUnicastDropped.Add(1)
		return
	}
	f.Endpoint.DeliverNetworkPacket(protocol, pkt)
}

// WritePackets implements stack.LinkEndpoint.
func (f *filterLink) WritePackets(pkts stack.PacketBufferList) (int, tcpip.Error) {
	n, err := f.Endpoint.WritePackets(pkts)
	switch err.(type) {
	case nil:
		f.writeFailures.Store(0)
	case *tcpip.ErrWouldBlock, *tcpip.ErrNoBufferSpace, *tcpip.ErrMessageTooLong:
		// Transient: the TUN queue is full or the packet is too big. The
		// packet is dropped and TCP retransmits.
	default:
		if f.writeFailures.Add(1) >= maxWriteFailures && f.onWriteError != nil &&
			f.writeFatal.CompareAndSwap(false, true) {
			f.onWriteError(err)
		}
	}
	return n, err
}

// unicastDestination reports whether the IP packet in pkt is addressed to a
// unicast destination. Packets too short to tell are passed on: the network
// layer drops them as malformed.
func unicastDestination(pkt *stack.PacketBuffer) bool {
	v, ok := pkt.Data().PullUp(1)
	if !ok {
		return true
	}
	switch header.IPVersion(v) {
	case header.IPv4Version:
		b, ok := pkt.Data().PullUp(header.IPv4MinimumSize)
		if !ok {
			return true
		}
		dst := header.IPv4(b).DestinationAddress()
		return !header.IsV4MulticastAddress(dst) && dst != header.IPv4Broadcast && !dst.Unspecified()
	case header.IPv6Version:
		b, ok := pkt.Data().PullUp(header.IPv6MinimumSize)
		if !ok {
			return true
		}
		dst := header.IPv6(b).DestinationAddress()
		return !header.IsV6MulticastAddress(dst) && !dst.Unspecified()
	default:
		return true
	}
}
