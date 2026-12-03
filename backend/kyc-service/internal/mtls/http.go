package mtls

import (
	"crypto/tls"
	"os"
)

// HTTPServerConfig returns the server TLS configuration for the operator audit
// listener, built from the same MTLS_* settings as the gRPC server. It is nil when
// MTLS_ENABLED is not "true".
func HTTPServerConfig() (*tls.Config, error) {
	if os.Getenv("MTLS_ENABLED") != "true" {
		return nil, nil
	}
	certificate, err := tls.LoadX509KeyPair(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"))
	if err != nil {
		return nil, err
	}
	pool, err := poolFrom(os.Getenv("MTLS_CA"))
	if err != nil {
		return nil, err
	}
	return &tls.Config{
		Certificates: []tls.Certificate{certificate},
		ClientAuth:   tls.RequireAndVerifyClientCert,
		ClientCAs:    pool,
		MinVersion:   tls.VersionTLS13,

		CurvePreferences: curvePreferences(),
	}, nil
}
