// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"context"
	"net"
	"sync"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/flow"
)

// ServeTCP answers the queries arriving on conn, the app side of the TCP
// connection peer to port 53 of the fake DNS (RFC 7766 framing: a 2-byte length
// before each message). Several queries may be in flight on the same
// connection; each answer is written as soon as it is ready, so answers may
// come out of order, as RFC 7766 allows. The session ends when the app
// closes its side, after idle without a query, or on a malformed message;
// the queries in flight are answered before conn is closed. life is
// cancelled when the engine stops.
func (r *Relay) ServeTCP(life context.Context, conn net.Conn, idle time.Duration, gen GenFunc, peer Peer) {
	var wg sync.WaitGroup
	defer func() { _ = conn.Close() }()
	defer wg.Wait()
	sess := r.newSession(flow.ProtoTCP, peer)
	var wmu sync.Mutex
	write := func(resp []byte) error {
		wmu.Lock()
		defer wmu.Unlock()
		if err := conn.SetWriteDeadline(time.Now().Add(idle)); err != nil {
			return err
		}
		return writeMsg(conn, resp)
	}
	slots := make(chan struct{}, maxTCPInFlight)
	release := func() { <-slots }
	for {
		if err := conn.SetReadDeadline(time.Now().Add(idle)); err != nil {
			return
		}
		q, err := readMsg(conn)
		if err != nil || !isQuery(q) {
			return
		}
		select {
		case slots <- struct{}{}:
		case <-life.Done():
			return
		}
		r.spawn(&wg, life, gen, q, TCP, write, release, sess)
	}
}
