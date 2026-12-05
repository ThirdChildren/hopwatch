// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"os"
	"sync"
	"time"
)

// dotConn is one DoT connection: many queries in flight, each with an ID
// of the engine (RFC 7858 section 3.3), the responses matched by ID by a
// reader goroutine that lives as long as the connection. An idle timer is
// armed only while the connection is open and has no query in flight.
type dotConn struct {
	f   *DoTForwarder
	srv *dotServer
	idx int
	raw net.Conn
	tc  *tls.Conn

	// wmu serialises the writes of the queries (one framed message per
	// write) and their deadlines.
	wmu sync.Mutex

	mu       sync.Mutex
	pending  map[uint16]chan []byte
	nextID   uint16
	inflight int
	// served counts the responses delivered: a connection that has
	// served before may have been closed by the server while idle.
	served  int
	idle    stopper
	idleSeq uint64
	// retired: no new query; closed when the last one ends.
	retired bool
	closed  bool
	err     error
	// dead is closed when the connection is closed.
	dead chan struct{}
}

func newDotConn(f *DoTForwarder, srv *dotServer, idx int, raw net.Conn, tc *tls.Conn) *dotConn {
	return &dotConn{
		f: f, srv: srv, idx: idx, raw: raw, tc: tc,
		pending: make(map[uint16]chan []byte),
		nextID:  uint16(rand.Uint32()),
		dead:    make(chan struct{}),
	}
}

// acquire reserves the connection for one query; false if it is closed or
// retired.
func (c *dotConn) acquire() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || c.retired {
		return false
	}
	c.inflight++
	c.stopIdleLocked()
	return true
}

// release ends a query: the last one arms the idle timer, or closes a
// retired connection.
func (c *dotConn) release() {
	c.mu.Lock()
	c.inflight--
	if c.inflight > 0 || c.closed {
		c.mu.Unlock()
		return
	}
	if c.retired {
		c.closeLocked(errReset)
		c.mu.Unlock()
		_ = c.raw.Close()
		return
	}
	c.armIdleLocked()
	c.mu.Unlock()
}

// armIdle arms the idle timer of a new connection that no query has
// taken yet (its dial outlived the queries that waited for it).
func (c *dotConn) armIdle() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.closed && c.inflight == 0 && c.idle == nil {
		c.armIdleLocked()
	}
}

func (c *dotConn) armIdleLocked() {
	c.idleSeq++
	seq := c.idleSeq
	c.idle = c.f.clock.AfterFunc(c.f.idleTimeout, func() { c.idleExpired(seq) })
}

// idleExpired closes the connection if it is still unused since the timer
// seq was armed. The close is graceful (TLS close_notify).
func (c *dotConn) idleExpired(seq uint64) {
	c.mu.Lock()
	if c.closed || c.inflight > 0 || seq != c.idleSeq {
		c.mu.Unlock()
		return
	}
	c.idle = nil
	c.closeLocked(errIdle)
	c.mu.Unlock()
	_ = c.tc.Close()
}

// retire stops new queries on the connection and closes it when the
// queries in flight end (at once if there is none).
func (c *dotConn) retire() {
	c.mu.Lock()
	c.retired = true
	if c.closed || c.inflight > 0 {
		c.mu.Unlock()
		return
	}
	c.closeLocked(errReset)
	c.mu.Unlock()
	_ = c.raw.Close()
}

// shutdown closes the connection at once (no close_notify) with the cause
// err; the queries in flight fail. Safe to call more than once and with
// the lock of the forwarder held.
func (c *dotConn) shutdown(err error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return
	}
	c.closeLocked(err)
	c.mu.Unlock()
	_ = c.raw.Close()
}

func (c *dotConn) closeLocked(err error) {
	c.closed = true
	c.err = err
	close(c.dead)
	c.stopIdleLocked()
}

func (c *dotConn) stopIdleLocked() {
	if c.idle != nil {
		c.idle.Stop()
		c.idle = nil
	}
	c.idleSeq++
}

// exchange sends query with an ID of the engine and waits for the
// response, at most QueryTimeout; the response gets the ID of query back.
// The connection must be acquired.
func (c *dotConn) exchange(ctx context.Context, query []byte) ([]byte, error) {
	c.mu.Lock()
	if c.closed {
		// Closed between acquire and now: nothing was sent, so a new
		// connection to the same address is tried.
		err := c.err
		c.mu.Unlock()
		return nil, connError(err, true)
	}
	reused := c.served > 0
	id := c.allocIDLocked()
	ch := make(chan []byte, 1)
	c.pending[id] = ch
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		if c.pending[id] == ch { // the reader may have handed the ID on
			delete(c.pending, id)
		}
		c.mu.Unlock()
	}()

	if err := c.write(padQuery(withID(query, id), PaddingBlock)); err != nil {
		c.shutdown(err)
		return nil, connError(err, reused)
	}
	timeout := make(chan struct{})
	t := c.f.clock.AfterFunc(c.f.queryTimeout, func() { close(timeout) })
	defer t.Stop()
	select {
	case resp := <-ch:
		return withQueryID(resp, query), nil
	case <-c.dead:
		select {
		case resp := <-ch:
			return withQueryID(resp, query), nil
		default:
		}
		c.mu.Lock()
		err := c.err
		c.mu.Unlock()
		return nil, connError(err, reused)
	case <-timeout:
		return nil, &DoTError{Class: ErrClassTimeout, Err: errQueryTimeout}
	case <-ctx.Done():
		return nil, context.Cause(ctx)
	}
}

// withQueryID gives resp (owned by the caller) the ID of query.
func withQueryID(resp, query []byte) []byte {
	binary.BigEndian.PutUint16(resp, msgID(query))
	return resp
}

// write sends one framed message within QueryTimeout.
func (c *dotConn) write(msg []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if err := c.tc.SetWriteDeadline(time.Now().Add(c.f.queryTimeout)); err != nil {
		return err
	}
	return writeMsg(c.tc, msg)
}

// allocIDLocked returns an ID not used by a query in flight.
func (c *dotConn) allocIDLocked() uint16 {
	for {
		id := c.nextID
		c.nextID++
		if _, used := c.pending[id]; !used {
			return id
		}
	}
}

// readLoop delivers the responses to the queries in flight until the
// connection fails or is closed, then forgets the connection.
func (c *dotConn) readLoop() {
	defer c.f.wg.Done()
	defer c.f.forget(c)
	defer func() {
		if p := recover(); p != nil {
			c.f.log.Error("recovered panic in dot reader")
			c.shutdown(errReset)
		}
	}()
	for {
		msg, err := readMsg(c.tc)
		if err != nil {
			c.shutdown(err)
			return
		}
		if len(msg) < headerLen || binary.BigEndian.Uint16(msg[2:])&flagQR == 0 {
			continue // not a response
		}
		id := msgID(msg)
		c.mu.Lock()
		ch := c.pending[id]
		delete(c.pending, id)
		if ch != nil {
			c.served++
		}
		c.mu.Unlock()
		if ch != nil {
			ch <- msg // buffered, one response per ID
		}
	}
}

// connError is the error of a query whose connection closed under it. A
// connection closed by the engine (Reset, SetServer, idle), or a reused
// connection lost otherwise (the server may close an idle connection just
// as a query is sent, RFC 7858 section 3.4), yields errReset: the query
// is sent once more on a new connection to the same address.
func connError(err error, reused bool) error {
	switch {
	case errors.Is(err, errReset), errors.Is(err, errIdle):
		return &DoTError{Class: ErrClassOther, Err: errReset}
	case errors.Is(err, os.ErrDeadlineExceeded):
		return &DoTError{Class: ErrClassTimeout, Err: err}
	case reused:
		return &DoTError{Class: ErrClassOther, Err: fmt.Errorf("%w: %w", errReset, err)}
	}
	return &DoTError{Class: ErrClassOther, Err: err}
}
