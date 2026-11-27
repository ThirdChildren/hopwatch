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
// This is API level api.1 (milestone M0). [Version] reports it as
// "engine/x.y.z+api.N"; the app checks N at startup. Adding functions,
// events or JSON fields is compatible and keeps N; renaming, removing or
// changing the meaning of anything increments N.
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
//   - [Stop] is idempotent. It blocks until every engine goroutine has exited
//     (at most 3 s), and closes the upstream sockets and the TUN fd. It must
//     not be called from the thread of a [Controller] or [EventSink]
//     callback: that would deadlock.
//   - [Controller.Protect] is called on Go goroutines (JNI-attached threads)
//     before connect(). If it returns false the connection is aborted (RST to
//     the app) and counted in protectErrors.
//   - [Controller.OwnerUID] is implemented by the app in api.1 but not yet
//     called by the engine; it is part of the interface so that api.1 does
//     not change when attribution arrives.
//   - [EventSink.OnEvents] receives batched events as a JSON array. In api.1
//     the only event is engine_error. The app must only enqueue the payload
//     and return: no heavy work on the calling thread.
//   - A TUN read or write failure is fatal: the engine emits
//     engine_error with fatal=true and stops by itself ([IsRunning] turns
//     false). The app then calls [Stop], which stays idempotent.
//   - [OnNetworkChanged] closes every upstream connection (RST to TCP apps,
//     UDP associations dropped) so that apps reconnect on the new network.
//   - The app calls Start, Stop and Stats from a background dispatcher
//     (Dispatchers.IO), never from the main thread.
//
// # Events
//
// engine_error, delivered through [EventSink.OnEvents]:
//
//	[{"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"..."}]
//
// code is one of tun_read, tun_write, panic, protect, stack. ts is in ms
// since the Unix epoch (UTC). With fatal=true the app stops the VPN and
// notifies the user; with fatal=false the engine keeps running (for example
// after a panic recovered in a single flow). msg never contains IP
// addresses, domain names or app names.
//
// The full contract, including later API levels, is in docs/ENGINE_API.md.
package mobile
