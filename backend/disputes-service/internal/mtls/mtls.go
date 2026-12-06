// Package mtls builds the gRPC transport credentials used for service-to-service
// mutual TLS. The same file is vendored into fraud-service, kyc-service and
// cards-service (each is its own Go module); keep the three copies identical.
//
// Environment:
//
//	MTLS_ENABLED          "true" turns mTLS on; anything else keeps plaintext (opt-out for tests only).
//	MTLS_CERT / MTLS_KEY  this service's leaf certificate and private key (PEM).
//	MTLS_CA               CA bundle (PEM) used to verify the peer.
//	MTLS_ALLOWED_CLIENTS  optional, server side: comma-separated identities (certificate
//	                      DNS SAN or CN) allowed to call this server. A client whose certificate
//	                      is signed by the CA but is not on the list is rejected during the
//	                      handshake. Empty means any client signed by the CA.
//	MTLS_PQ_REQUIRED      "true" restricts key exchange to the hybrid post-quantum group
//	                      X25519MLKEM768 on both server and client, so a peer without hybrid
//	                      PQ key exchange is refused. Default off: Go's default curve
//	                      preferences apply, which already offer X25519MLKEM768 first and fall
//	                      back to classical groups.
//
// TLS 1.3 is the minimum version (the hybrid ML-KEM groups need it).
package mtls

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"os"
	"strings"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
)

// curvePreferences returns nil (Go's defaults, X25519MLKEM768 first) unless
// MTLS_PQ_REQUIRED is "true", in which case only the hybrid group is offered.
func curvePreferences() []tls.CurveID {
	if os.Getenv("MTLS_PQ_REQUIRED") == "true" {
		return []tls.CurveID{tls.X25519MLKEM768}
	}
	return nil
}

// Enabled reports whether mutual TLS is switched on.
func Enabled() bool { return os.Getenv("MTLS_ENABLED") == "true" }

// ServerOption returns the server credentials, or nil when mTLS is disabled.
// Clients must present a certificate signed by MTLS_CA and, when
// MTLS_ALLOWED_CLIENTS is set, one whose identity is on that list.
func ServerOption() (grpc.ServerOption, error) {
	if !Enabled() {
		return nil, nil
	}
	config, err := serverConfig(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"), os.Getenv("MTLS_CA"), os.Getenv("MTLS_ALLOWED_CLIENTS"))
	if err != nil {
		return nil, err
	}
	return grpc.Creds(credentials.NewTLS(config)), nil
}

// DialOption returns the client credentials; plaintext when mTLS is disabled.
func DialOption(serverName string) (grpc.DialOption, error) {
	if !Enabled() {
		return grpc.WithTransportCredentials(insecure.NewCredentials()), nil
	}
	config, err := clientConfig(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"), os.Getenv("MTLS_CA"), serverName)
	if err != nil {
		return nil, err
	}
	return grpc.WithTransportCredentials(credentials.NewTLS(config)), nil
}

func serverConfig(certFile, keyFile, caFile, allowed string) (*tls.Config, error) {
	certificate, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return nil, err
	}
	pool, err := poolFrom(caFile)
	if err != nil {
		return nil, err
	}
	config := &tls.Config{
		Certificates: []tls.Certificate{certificate},
		ClientAuth:   tls.RequireAndVerifyClientCert,
		ClientCAs:    pool,
		MinVersion:   tls.VersionTLS13,

		CurvePreferences: curvePreferences(),
	}
	if identities := splitList(allowed); len(identities) > 0 {
		// VerifyConnection also runs on resumed sessions, unlike VerifyPeerCertificate.
		config.VerifyConnection = func(state tls.ConnectionState) error {
			return checkIdentity(state, identities)
		}
	}
	return config, nil
}

func clientConfig(certFile, keyFile, caFile, serverName string) (*tls.Config, error) {
	certificate, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return nil, err
	}
	pool, err := poolFrom(caFile)
	if err != nil {
		return nil, err
	}
	return &tls.Config{
		Certificates: []tls.Certificate{certificate},
		RootCAs:      pool,
		ServerName:   serverName,
		MinVersion:   tls.VersionTLS13,

		CurvePreferences: curvePreferences(),
	}, nil
}

func checkIdentity(state tls.ConnectionState, allowed []string) error {
	if len(state.PeerCertificates) == 0 {
		return errors.New("mtls: no client certificate presented")
	}
	leaf := state.PeerCertificates[0]
	names := append([]string{leaf.Subject.CommonName}, leaf.DNSNames...)
	for _, name := range names {
		for _, want := range allowed {
			if name != "" && name == want {
				return nil
			}
		}
	}
	return fmt.Errorf("mtls: client identity %q is not allowed", leaf.Subject.CommonName)
}

func splitList(value string) []string {
	var out []string
	for _, part := range strings.Split(value, ",") {
		if part = strings.TrimSpace(part); part != "" {
			out = append(out, part)
		}
	}
	return out
}

func poolFrom(path string) (*x509.CertPool, error) {
	pem, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("mtls: no certificates found in %s", path)
	}
	return pool, nil
}
