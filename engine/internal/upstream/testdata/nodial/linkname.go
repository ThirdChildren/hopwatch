// Counter-proof of ADR-054: go:linkname reaches unexported functions
// (here the socket() wrapper of syscall) without naming them.
package fake

import _ "unsafe"

//go:linkname sock syscall.socket
func sock(domain, typ, proto int) (int, error)
