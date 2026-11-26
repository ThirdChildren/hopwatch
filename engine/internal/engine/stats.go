// SPDX-License-Identifier: GPL-3.0-or-later

package engine

import "encoding/json"

// Stats is the api.1 snapshot returned by mobile.Stats as JSON. Later API
// levels may add fields but never remove or rename existing ones.
type Stats struct {
	UptimeMs          int64 `json:"uptimeMs"`
	TCPActive         int64 `json:"tcpActive"`
	UDPActive         int64 `json:"udpActive"`
	TCPOpened         int64 `json:"tcpOpened"`
	UDPOpened         int64 `json:"udpOpened"`
	BytesUp           int64 `json:"bytesUp"`
	BytesDown         int64 `json:"bytesDown"`
	DialErrors        int64 `json:"dialErrors"`
	ProtectErrors     int64 `json:"protectErrors"`
	UDPDropped        int64 `json:"udpDropped"`
	NonUnicastDropped int64 `json:"nonUnicastDropped"`
}

// JSON encodes the snapshot. Stats only holds integers, so encoding cannot
// fail; the fallback keeps the result valid JSON regardless.
func (s Stats) JSON() string {
	b, err := json.Marshal(s)
	if err != nil {
		return "{}"
	}
	return string(b)
}
