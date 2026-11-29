// Counter-proof of ADR-047: net.Resolve*Addr may resolve a host name with
// an unprotected socket.
package fake

import "net"

func resolve() {
	_, _ = net.ResolveTCPAddr("tcp", "example.org:443")
	_, _ = net.ResolveUDPAddr("udp", "example.org:443")
	_, _ = net.ResolveIPAddr("ip", "example.org")
	_, _ = net.ResolveUnixAddr("unix", "/tmp/x")
}
