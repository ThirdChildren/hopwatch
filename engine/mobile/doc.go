// SPDX-License-Identifier: GPL-3.0-or-later

// Package mobile is the only package exposed to gomobile (the public API of
// the HopWatch network engine). It contains glue only: it validates input,
// converts types and delegates to the internal packages.
//
// Built with `gomobile bind -javapkg dev.hopwatch.engine`, the Java classes
// are dev.hopwatch.engine.mobile.Mobile (package functions),
// dev.hopwatch.engine.mobile.Controller and dev.hopwatch.engine.mobile.EventSink.
//
// # API level
//
// This is API level api.2 (milestone M1, ADR-040). [Version] reports it as
// "engine/x.y.z+api.N"; the app checks N at startup with an exact match.
// Adding functions, events or JSON fields is compatible and keeps N;
// renaming, removing or changing the meaning of anything increments N.
// api.2 is not compatible with api.1: OwnerUID is now called for every
// flow, OnEvents may block and the flow events are new.
//
// # Contract
//
//   - File descriptor ownership: [Start] takes ownership of tunFd (the app
//     obtains it with ParcelFileDescriptor.detachFd()) and always closes it,
//     even when it returns an error. The app never closes it. The engine
//     switches the fd to non-blocking mode itself and polls it (gVisor
//     fdbased), so VpnService.Builder.setBlocking is not needed.
//   - [Start] does not block: it sets up the stack, starts the goroutines and
//     returns. It fails if the engine is already running or the
//     configuration is invalid.
//   - [Stop] is idempotent. It emits flow_close (reason "stop") for every
//     open flow, delivers the last payload and blocks until every engine
//     goroutine has exited (at most 3 s); it closes the upstream sockets and
//     the TUN fd. It must not be called from the thread of a [Controller] or
//     [EventSink] callback, and the app must keep consuming OnEvents while
//     it waits for Stop (no lock shared between the consumer and Stop).
//   - [Controller.Protect] is called on Go goroutines (JNI-attached threads)
//     before connect(). If it returns false the connection is aborted (RST to
//     the app) and counted in protectErrors.
//   - [Controller.OwnerUID] is called once per flow (ADR-041): for TCP in
//     parallel with the upstream dial, awaited (at most 2 s) before the
//     handshake with the app or the RST; for UDP before the dial. Never on
//     the packet path. -1 is counted in uidUnknown.
//   - [EventSink.OnEvents] receives batched events as a JSON array, at most
//     1000 events per call, from a single goroutine, at most once per
//     batchIntervalMs except when catching up with a backlog. It may block
//     (backpressure): the engine keeps forwarding and queues up to 8192
//     events (updates of the same flow are merged); beyond that new events
//     are dropped, counted in eventsDropped and reported by an
//     events_dropped event at the start of the next payload.
//   - A TUN read or write failure is fatal: the engine emits
//     engine_error with fatal=true and stops by itself ([IsRunning] turns
//     false). The app then calls [Stop], which stays idempotent.
//   - [OnNetworkChanged] closes every upstream connection (RST to TCP apps,
//     UDP associations dropped) so that apps reconnect on the new network.
//   - [UpdateConfig] changes dnsServers, dnsUpstream, dotServer,
//     dnsFallback and flowUpdateIntervalMs while running.
//   - With fakeDns set, UDP and TCP to port 53 of that address go to the
//     fake DNS of the engine. With dnsUpstream "network" it relays each
//     query unchanged to the dnsServers (2 s per server, then the next
//     one); with "dot" it sends it over DNS over TLS to dotServer (port
//     853, certificate verified against dotServer.name and the system CAs
//     not disabled by the user, no TLS session resumption, one connection
//     with many queries in flight, closed after 30 s without queries; 4 s
//     per query in all, 5 s per connection and handshake, 3 s per query
//     and address, the next address after a failure or after 1 s still
//     connecting; after a failure on every address, 20 s in which the
//     queries fail at once, then one query at a time tries again). A
//     server answering SERVFAIL, NOTIMP or REFUSED is followed by the
//     next one. When no server answers the engine answers SERVFAIL
//     itself, or, with dnsFallback "network" after a DoT failure, relays
//     the query in clear text to the dnsServers. TCP
//     to any other port of fakeDns (853 included), or beyond 64 TCP
//     connections at a time, is reset at once and UDP to another port
//     dropped. dnsServers and dotServer.addrs may not contain fakeDns, an
//     address of its /30 nor a loopback address. Nothing is ever dialed
//     towards fakeDns, and these exchanges (DoT connections included) are
//     not flows.
//   - [LoadGeoDB] loads the country and ASN databases into a registry of
//     the process, independent of Start and Stop; the flows opened
//     afterwards carry geo in flow_open. [LookupGeo] looks addresses up in
//     batches (for flows opened before the databases were loaded).
//   - The app calls Start, Stop, Stats, UpdateConfig, LoadGeoDB and
//     LookupGeo from a background dispatcher (Dispatchers.IO), never from
//     the main thread.
//
// # Events
//
// Delivered through [EventSink.OnEvents]; ts is in ms since the Unix epoch
// (UTC):
//
//	[{"t":"flow_open","id":1842,"ts":1764150000123,"proto":6,
//	  "src":"10.111.222.1:48211","dst":"203.0.113.53:443","uid":10234,
//	  "domain":"www.example.org","domainSrc":"dns","dnsName":"www.example.org"},
//	 {"t":"flow_update","id":1842,"ts":1764150006200,"up":5120,"down":20480,
//	  "alpn":"h2","ech":true,"domain":"public.example","domainSrc":"sni_outer",
//	  "sniOuter":"public.example"},
//	 {"t":"dns","ts":1764150000100,"qname":"www.example.org","qtype":"A","rcode":0,
//	  "answers":["edge.cdn.example","203.0.113.53"],"ttl":60,"uid":1051,
//	  "via":"fake","upstream":"dot","origin":"resolver","ms":23},
//	 {"t":"flow_close","id":1842,"ts":1764150030000,"up":6144,"down":40960,"reason":"fin"},
//	 {"t":"flow_close","id":1843,"ts":1764150031001,"up":0,"down":0,
//	  "reason":"dial_failed","err":"unreachable"},
//	 {"t":"dns_upstream","ts":1764150000500,"state":"failing","err":"tls_verify"},
//	 {"t":"events_dropped","ts":1764150040000,"n":42},
//	 {"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"..."}]
//
// flow_open is emitted when the upstream is connected (or together with
// flow_close for a failed dial); its ts is the arrival of the first packet
// (SYN or first datagram). id is unique within one run of [Start]. src is
// the app side as seen on the TUN, dst the original destination. geo
// ({"cc":"US","asn":64500,"org":"Example Org","acc":"country"}) is the
// location of the destination: fields omitted when unknown, acc "country"
// or "none"; a private or special destination has {"acc":"none"} without
// lookup, and geo is absent when no database is loaded. domain and
// domainSrc (sni, http, sni_outer, dns or none, in this order of
// priority) name the destination; alpn and ech come from the TLS
// ClientHello. dnsName is the name asked to the DNS for the destination
// address (IP->name cache), even when another source names the flow; a
// name found only after flow_open comes in flow_update and becomes the
// domain only if the flow has none. With ech true the outer server_name
// is always in sniOuter; if it is a known ECH front (curated table of the
// engine, public names of the DNS answers of the run, echFronts of the
// configuration) it is also echFront (the client-facing server, usually
// not the destination) and the domain is left alone; otherwise it becomes
// the domain with domainSrc sni_outer, over a DNS name (with GREASE ECH,
// the common case, it is the real name). A front learnt from DNS answers
// that is the dnsName of the flow names it as sni_outer. flow_update
// carries absolute counters (payload bytes, up = app to
// upstream), only for flows with new bytes or metadata, at most once per
// flowUpdateIntervalMs; a single timer serves all flows and does not run
// while no flow changes. flow_close carries the final counters and reason:
// fin, rst, idle, network_change, stop, error or dial_failed (with err =
// refused, timeout, unreachable, permission, other or protect).
//
// dns reports a DNS response: one per answer of the fake DNS (via fake,
// uid of the query socket, usually netd's, -1 if unknown) and one per
// response observed on a UDP/53 flow of an app towards another server
// (via passive, with flowId and the uid of the flow). qname (lower case,
// no trailing dot) and qtype ("A", "AAAA", "HTTPS", ... or "TYPE<n>") are
// the question; answers the addresses and CNAME targets of the answer
// section, in order, at most 16; ech the ECH public names of its HTTPS
// and SVCB records, at most 16, omitted when none; ttl the smallest TTL
// of the answer section, omitted when empty. origin is resolver (the
// response of a resolver, rcode as received, NXDOMAIN of a filtering
// resolver included; with via fake, upstream is network, dot or
// fallback) or engine (a SERVFAIL built by the engine, rcode 2, with err:
// overload, no_servers, or the class of the last failure as in
// dns_upstream, never an upstream). ms is the time from the query to the
// answer written to the app, failover to other servers included (for a
// passive response, from the matching query; omitted if none was seen).
// A truncated UDP answer of the fake DNS (TC) gives no event: the event
// comes from the TCP retry. Queries and responses without a question that
// parses give no event (Stats dnsMalformed).
//
// dns_upstream reports a change of the DoT upstream (Stats.dotState: off,
// idle, ok, failing), never one event per query and none at Start; err,
// only with failing, is tls_verify (certificate not valid for the name,
// expired or not issued by a system CA), tls_handshake, timeout, refused,
// unreachable, permission, protect or other. It never carries an address
// or a name, and it is never dropped: with the event queue full the last
// state replaces the one still waiting.
//
// engine_error code is one of tun_read, tun_write, panic, protect, stack.
// With fatal=true the app stops the VPN and notifies the user; with
// fatal=false the engine keeps running (for example after a panic
// recovered in a single flow). msg never contains IP addresses, domain
// names or app names.
//
// The full contract, including later API levels, is in docs/ENGINE_API.md.
package mobile
