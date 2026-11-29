// Counter-proof of ADR-047: crypto/tls dials on its own. tls.Client on a
// connection from upstream.Dialer is allowed (see clean.go).
package fake

import "crypto/tls"

func dialTLS() {
	_, _ = tls.Dial("tcp", "192.0.2.1:853", nil)
	_, _ = tls.DialWithDialer(nil, "tcp", "192.0.2.1:853", nil)
	_ = &tls.Dialer{}
}
