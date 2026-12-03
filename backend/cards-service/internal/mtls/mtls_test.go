package mtls

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
)

type pki struct {
	dir string
	ca  *x509.Certificate
	key *ecdsa.PrivateKey
}

func newPKI(t *testing.T) *pki {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test-ca"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), IsCA: true,
		KeyUsage: x509.KeyUsageCertSign, BasicConstraintsValid: true}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	ca, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	p := &pki{dir: t.TempDir(), ca: ca, key: key}
	writePEM(t, filepath.Join(p.dir, "ca.crt"), "CERTIFICATE", der)
	return p
}

// issue writes <name>.crt/.key signed by the CA, with CN and DNS SAN set to name.
func (p *pki) issue(t *testing.T, name string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: pkix.Name{CommonName: name},
		DNSNames: []string{name}, IPAddresses: []net.IP{net.ParseIP("127.0.0.1")},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth}}
	der, err := x509.CreateCertificate(rand.Reader, template, p.ca, &key.PublicKey, p.key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	writePEM(t, filepath.Join(p.dir, name+".crt"), "CERTIFICATE", der)
	writePEM(t, filepath.Join(p.dir, name+".key"), "EC PRIVATE KEY", keyDER)
}

func writePEM(t *testing.T, path, kind string, der []byte) {
	t.Helper()
	if err := os.WriteFile(path, pem.EncodeToMemory(&pem.Block{Type: kind, Bytes: der}), 0o600); err != nil {
		t.Fatal(err)
	}
}

func (p *pki) path(name string) string { return filepath.Join(p.dir, name) }

func (p *pki) useIdentity(t *testing.T, name string) {
	t.Setenv("MTLS_ENABLED", "true")
	t.Setenv("MTLS_CA", p.path("ca.crt"))
	t.Setenv("MTLS_CERT", p.path(name+".crt"))
	t.Setenv("MTLS_KEY", p.path(name+".key"))
}

func startServer(t *testing.T, p *pki, allowed string) string {
	t.Helper()
	p.useIdentity(t, "fraud-service")
	t.Setenv("MTLS_ALLOWED_CLIENTS", allowed)
	option, err := ServerOption()
	if err != nil || option == nil {
		t.Fatalf("server option: %v %v", option, err)
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := grpc.NewServer(option)
	healthpb.RegisterHealthServer(server, health.NewServer())
	go server.Serve(listener)
	t.Cleanup(server.Stop)
	return listener.Addr().String()
}

func check(addr string, option grpc.DialOption) error {
	conn, err := grpc.NewClient(addr, option)
	if err != nil {
		return err
	}
	defer conn.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, err = healthpb.NewHealthClient(conn).Check(ctx, &healthpb.HealthCheckRequest{})
	return err
}

func TestClientsOnTheAllowlistAreAccepted(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "transactions-service")
	addr := startServer(t, p, "cards-service, transactions-service")
	p.useIdentity(t, "transactions-service")
	option, err := DialOption("fraud-service")
	if err != nil {
		t.Fatal(err)
	}
	if err := check(addr, option); err != nil {
		t.Fatalf("allowed client rejected: %v", err)
	}
}

func TestSignedClientOffTheAllowlistIsRejected(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "frontend")
	addr := startServer(t, p, "cards-service,transactions-service")
	p.useIdentity(t, "frontend")
	option, err := DialOption("fraud-service")
	if err != nil {
		t.Fatal(err)
	}
	if err := check(addr, option); err == nil {
		t.Fatal("client with a valid certificate but a disallowed identity was accepted")
	}
}

func TestEmptyAllowlistAcceptsAnyClientSignedByTheCA(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "frontend")
	addr := startServer(t, p, "")
	p.useIdentity(t, "frontend")
	option, err := DialOption("fraud-service")
	if err != nil {
		t.Fatal(err)
	}
	if err := check(addr, option); err != nil {
		t.Fatalf("client rejected: %v", err)
	}
}

func TestPlaintextAndForeignCAClientsAreRejected(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	addr := startServer(t, p, "")
	if err := check(addr, grpc.WithTransportCredentials(insecure.NewCredentials())); err == nil {
		t.Fatal("plaintext client reached an mTLS server")
	}
	other := newPKI(t)
	other.issue(t, "cards-service")
	other.useIdentity(t, "cards-service")
	t.Setenv("MTLS_CA", p.path("ca.crt")) // trust the server's CA, present a certificate from another CA
	option, err := DialOption("fraud-service")
	if err != nil {
		t.Fatal(err)
	}
	if err := check(addr, option); err == nil {
		t.Fatal("client certificate from an untrusted CA was accepted")
	}
}

func TestDisabledMeansPlaintextAndNoServerOption(t *testing.T) {
	t.Setenv("MTLS_ENABLED", "false")
	if option, err := ServerOption(); option != nil || err != nil {
		t.Fatalf("got %v %v", option, err)
	}
	if option, err := DialOption("x"); option == nil || err != nil {
		t.Fatalf("got %v %v", option, err)
	}
}

func TestEnabledWithoutCertificatesFailsClosed(t *testing.T) {
	t.Setenv("MTLS_ENABLED", "true")
	t.Setenv("MTLS_CERT", filepath.Join(t.TempDir(), "missing.crt"))
	t.Setenv("MTLS_KEY", filepath.Join(t.TempDir(), "missing.key"))
	if _, err := ServerOption(); err == nil {
		t.Fatal("server started without certificates")
	}
}

func startTLSListener(t *testing.T, p *pki) string {
	t.Helper()
	p.useIdentity(t, "fraud-service")
	config, err := serverConfig(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"), os.Getenv("MTLS_CA"), "")
	if err != nil {
		t.Fatal(err)
	}
	return serveTLS(t, config)
}

func serveTLS(t *testing.T, config *tls.Config) string {
	t.Helper()
	listener, err := tls.Listen("tcp", "127.0.0.1:0", config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				if tc, ok := conn.(*tls.Conn); ok && tc.Handshake() == nil {
					_, _ = conn.Write([]byte("ok"))
				}
			}()
		}
	}()
	return listener.Addr().String()
}

func dialTLS(t *testing.T, addr string, mutate func(*tls.Config)) (*tls.Conn, error) {
	t.Helper()
	config, err := clientConfig(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"), os.Getenv("MTLS_CA"), "fraud-service")
	if err != nil {
		t.Fatal(err)
	}
	if mutate != nil {
		mutate(config)
	}
	conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 3 * time.Second}, "tcp", addr, config)
	if err != nil {
		return nil, err
	}
	// TLS 1.3 reports a rejected client certificate on the first read.
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := conn.Read(make([]byte, 2)); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

func TestHandshakeUsesHybridPostQuantumKeyExchangeByDefault(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "transactions-service")
	addr := startTLSListener(t, p)
	p.useIdentity(t, "transactions-service")
	conn, err := dialTLS(t, addr, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	state := conn.ConnectionState()
	if state.Version != tls.VersionTLS13 {
		t.Fatalf("version = %#x, want TLS 1.3", state.Version)
	}
	if state.CurveID != tls.X25519MLKEM768 {
		t.Fatalf("curve = %v, want X25519MLKEM768", state.CurveID)
	}
}

func TestPQRequiredRefusesClassicalOnlyClient(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "transactions-service")
	t.Setenv("MTLS_PQ_REQUIRED", "true")
	addr := startTLSListener(t, p)
	p.useIdentity(t, "transactions-service")
	conn, err := dialTLS(t, addr, nil)
	if err != nil {
		t.Fatalf("hybrid client refused: %v", err)
	}
	if conn.ConnectionState().CurveID != tls.X25519MLKEM768 {
		t.Fatalf("curve = %v", conn.ConnectionState().CurveID)
	}
	conn.Close()
	conn, err = dialTLS(t, addr, func(c *tls.Config) { c.CurvePreferences = []tls.CurveID{tls.X25519} })
	if err == nil {
		conn.Close()
		t.Fatal("classical-only client was accepted by a PQ-required server")
	}
}

func TestPQRequiredClientRefusesClassicalOnlyServer(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "transactions-service")
	p.useIdentity(t, "fraud-service")
	config, err := serverConfig(os.Getenv("MTLS_CERT"), os.Getenv("MTLS_KEY"), os.Getenv("MTLS_CA"), "")
	if err != nil {
		t.Fatal(err)
	}
	config.CurvePreferences = []tls.CurveID{tls.X25519}
	addr := serveTLS(t, config)
	p.useIdentity(t, "transactions-service")
	t.Setenv("MTLS_PQ_REQUIRED", "true")
	if conn, err := dialTLS(t, addr, nil); err == nil {
		conn.Close()
		t.Fatal("PQ-required client connected to a classical-only server")
	}
}

func TestTLS12OnlyClientIsRefused(t *testing.T) {
	p := newPKI(t)
	p.issue(t, "fraud-service")
	p.issue(t, "transactions-service")
	addr := startTLSListener(t, p)
	p.useIdentity(t, "transactions-service")
	conn, err := dialTLS(t, addr, func(c *tls.Config) { c.MinVersion = tls.VersionTLS12; c.MaxVersion = tls.VersionTLS12 })
	if err == nil {
		conn.Close()
		t.Fatal("TLS 1.2-only client was accepted")
	}
}
