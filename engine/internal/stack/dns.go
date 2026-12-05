// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import (
	"context"
	"io"
	"net/netip"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"

	"github.com/ThirdChildren/hopwatch/engine/internal/dns"
	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// The fake DNS (ADR-039). The traffic of the apps to Config.FakeDNS never
// leaves the phone as such and is not a flow: UDP and TCP to port 53 go to
// the relay (Config.DNS), which forwards the queries through its own
// Forwarder; TCP to any other port (853 included: the opportunistic DoT of
// netd then falls back to UDP/53 at once) gets a RST, UDP to any other port
// is dropped. Nothing is ever dialed towards the fake DNS address.

// dnsPort is the only port of the fake DNS that answers.
const dnsPort = 53

// isFakeDNS reports whether a is the fake DNS address (interception on).
func (st *Stack) isFakeDNS(a netip.Addr) bool {
	return st.cfg.FakeDNS.IsValid() && a == st.cfg.FakeDNS
}

// currentGen returns the context of the current network generation.
func (st *Stack) currentGen() context.Context {
	st.mu.Lock()
	defer st.mu.Unlock()
	return st.gen
}

// handleFakeDNSUDP is handleUDP for a datagram to the fake DNS; it runs on
// the link dispatcher goroutine with st.mu held and must not block.
func (st *Stack) handleFakeDNSUDP(r *udp.ForwarderRequest, dst netip.AddrPort) {
	if dst.Port() != dnsPort {
		st.cnt.DNSRejected.Add(1)
		return // dropped: nothing listens there
	}
	if len(st.udpAssocs)+st.dnsUDP >= st.cfg.MaxUDPAssociations {
		st.cnt.UDPDropped.Add(1)
		return
	}
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		st.log.Debug("fake dns udp endpoint failed", "err", err)
		return
	}
	conn := gonet.NewUDPConn(&wq, ep)
	st.dnsConns[conn] = false
	st.dnsUDP++
	peer := dns.Peer{Src: source(r.ID()), Dst: dst}
	st.wg.Add(1)
	go func() {
		defer st.wg.Done()
		st.serveDNS(conn, peer)
	}()
}

// handleFakeDNSTCP is handleTCP for a SYN to the fake DNS: port 53 is
// served by the relay, up to MaxDNSTCPSessions connections at a time; any
// other port, and port 53 beyond the limit, is reset at once (counted in
// DNSRejected). The caller holds a wg slot.
func (st *Stack) handleFakeDNSTCP(r *tcp.ForwarderRequest, dst netip.AddrPort) {
	if dst.Port() != dnsPort || !st.reserveDNSTCP() {
		st.cnt.DNSRejected.Add(1)
		r.Complete(true) // RST
		return
	}
	peer := dns.Peer{Src: source(r.ID()), Dst: dst} // before Complete, which releases the SYN
	var wq waiter.Queue
	ep, terr := r.CreateEndpoint(&wq)
	if terr != nil {
		st.releaseDNSTCP()
		st.log.Debug("fake dns tcp handshake failed", "err", terr)
		r.Complete(true)
		return
	}
	r.Complete(false)
	conn := gonet.NewTCPConn(&wq, ep)
	st.mu.Lock()
	if st.closing {
		st.dnsTCP--
		st.mu.Unlock()
		ep.Abort()
		return
	}
	st.dnsConns[conn] = true
	st.mu.Unlock()
	st.serveDNS(conn, peer)
}

// reserveDNSTCP takes one of the MaxDNSTCPSessions slots of the TCP
// sessions to the fake DNS (they do not count against the UDP limit).
func (st *Stack) reserveDNSTCP() bool {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closing || st.dnsTCP >= st.cfg.MaxDNSTCPSessions {
		return false
	}
	st.dnsTCP++
	return true
}

func (st *Stack) releaseDNSTCP() {
	st.mu.Lock()
	st.dnsTCP--
	st.mu.Unlock()
}

// serveDNS runs a relay session on conn until it ends, then forgets conn.
// The caller holds a wg slot.
func (st *Stack) serveDNS(conn io.Closer, peer dns.Peer) {
	defer func() {
		st.mu.Lock()
		if isTCP, ok := st.dnsConns[conn]; ok {
			delete(st.dnsConns, conn)
			if isTCP {
				st.dnsTCP--
			} else {
				st.dnsUDP--
			}
		}
		st.mu.Unlock()
		_ = conn.Close()
	}()
	defer st.recoverFlow("dns", nil)
	switch c := conn.(type) {
	case *gonet.TCPConn:
		st.cfg.DNS.ServeTCP(st.life, c, st.cfg.DNSIdleTimeout, st.currentGen, peer)
	case *gonet.UDPConn:
		st.cfg.DNS.ServeUDP(st.life, c, st.cfg.DNSIdleTimeout, st.currentGen, peer)
	}
}

// dnsMeta returns the metadata of a flow towards dst known before it
// opens: the name of the IP->name cache, as dnsName and as the domain
// with source dns (ADR-039 point 5, ADR-075).
func (st *Stack) dnsMeta(dst netip.AddrPort) flow.Meta {
	name := st.cfg.Names.Lookup(dst.Addr())
	if name == "" {
		return flow.Meta{}
	}
	return flow.Meta{Domain: name, DomainSrc: flow.DomainDNS, DNSName: name}
}
