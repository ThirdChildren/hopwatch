// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"context"
	"errors"
	"fmt"
	"sync/atomic"
)

// Selector is the Forwarder of the fake DNS: it sends each query in clear
// text to the DNS servers of the network (dnsUpstream "network", ADR-039)
// or over DoT (dnsUpstream "dot", ADR-051). In DoT mode a query that
// failed on every address of the resolver, or was refused in its
// hold-down window, gets an error, hence a SERVFAIL of the engine
// (dnsFallback "none", the default), or is sent in clear text to the DNS
// servers of the network (dnsFallback "network"). Only a failure of DoT
// falls back: an answer of the resolver, SERVFAIL included, is final, and
// a query cut off by a network change, by a change of the resolver or by
// the stop is never sent in clear text. A query whose resolver was turned
// off by a switch to dnsUpstream "network" follows the new mode.
type Selector struct {
	network *NetworkForwarder
	dot     *DoTForwarder

	dotMode   atomic.Bool
	fallback  atomic.Bool
	fallbacks atomic.Int64
}

// NewSelector returns a selector in network mode without fallback. dot may
// be nil only if DoT mode is never set.
func NewSelector(network *NetworkForwarder, dot *DoTForwarder) (*Selector, error) {
	if network == nil {
		return nil, errors.New("dns: nil NetworkForwarder")
	}
	return &Selector{network: network, dot: dot}, nil
}

// SetMode selects DoT (dot true) or the network DNS, and the fallback of
// DoT. Switching to DoT requires a resolver on the DoTForwarder first;
// switching away from it is followed by DoTForwarder.SetServer(nil).
func (s *Selector) SetMode(dot, fallback bool) {
	s.fallback.Store(fallback)
	s.dotMode.Store(dot && s.dot != nil)
}

// Fallbacks returns the queries sent in clear text after a DoT failure
// (Stats.dnsFallbacks).
func (s *Selector) Fallbacks() int64 { return s.fallbacks.Load() }

// Forward implements Forwarder.
func (s *Selector) Forward(ctx context.Context, query []byte, t Transport) (Answer, error) {
	if !s.dotMode.Load() {
		return s.network.Forward(ctx, query, t)
	}
	resp, err := s.dot.Forward(ctx, query)
	if err == nil {
		if t == UDP {
			resp = fitUDP(query, resp)
		}
		return Answer{Msg: resp, Upstream: UpstreamDoT}, nil
	}
	if errors.Is(err, errSuperseded) || errors.Is(err, errDoTOff) {
		if s.dotMode.Load() || ctx.Err() != nil {
			return Answer{}, err // not a failure of DoT: no fallback
		}
		return s.network.Forward(ctx, query, t) // the configured mode now
	}
	if ctx.Err() != nil || !s.fallback.Load() || !s.network.HasServers() {
		return Answer{}, err
	}
	s.fallbacks.Add(1)
	ans, ferr := s.network.Forward(ctx, query, t)
	if ferr != nil {
		return Answer{}, fmt.Errorf("dns fallback after %w: %w", err, ferr)
	}
	ans.Upstream = UpstreamFallback
	return ans, nil
}
