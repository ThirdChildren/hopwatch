// Counter-proof of TestNoVerificationBypass (ADR-051 point 2): each field
// below can skip or replace the verification of a TLS certificate, or
// resume a session (ADR-079). Never compiled (testdata).
package fake

import (
	"crypto/tls"
	"crypto/x509"
)

func insecure() *tls.Config {
	return &tls.Config{
		InsecureSkipVerify: true,
		VerifyPeerCertificate: func([][]byte, [][]*x509.Certificate) error {
			return nil
		},
		VerifyConnection:   func(tls.ConnectionState) error { return nil },
		ClientSessionCache: tls.NewLRUClientSessionCache(8),
	}
}
