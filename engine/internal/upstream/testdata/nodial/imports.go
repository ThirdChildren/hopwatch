// Counter-proof of ADR-028 and ADR-047: packages that open connections.
// golang.org/x/net/dns/dnsmessage is allowed (see clean.go).
package fake

import (
	_ "net/http"
	_ "net/http/httptest"
	_ "net/http/httputil"

	_ "golang.org/x/net/http2"
	_ "golang.org/x/net/ipv4"
	_ "golang.org/x/net/proxy"

	_ "net/rpc"
	_ "net/smtp"
)
