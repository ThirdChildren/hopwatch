// SPDX-License-Identifier: GPL-3.0-or-later

package stack

import "sync"

// bufSize is the size of the copy buffers: large enough for any UDP
// datagram and for a few TCP segments per read.
const bufSize = 64 << 10

var bufPool = sync.Pool{New: func() any {
	b := make([]byte, bufSize)
	return &b
}}

func getBuf() *[]byte  { return bufPool.Get().(*[]byte) }
func putBuf(b *[]byte) { bufPool.Put(b) }
