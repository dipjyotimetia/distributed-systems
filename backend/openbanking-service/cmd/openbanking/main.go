package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/bank"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/httpapi"
	otelsetup "github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/otel"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/store"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

// minSecretBytes is the HS256 key floor (256 bits) for the signing secrets.
const minSecretBytes = 32

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	shutdown, err := otelsetup.Init(ctx, "openbanking-service")
	if err != nil {
		log.Fatal(err)
	}
	defer func() { _ = shutdown(context.Background()) }()

	jwtSecret := required("JWT_SECRET")
	tokenSecret := required("OPENBANKING_TOKEN_SECRET")
	internalSecret := required("OPENBANKING_INTERNAL_SECRET")
	for key, value := range map[string]string{"OPENBANKING_TOKEN_SECRET": tokenSecret, "OPENBANKING_INTERNAL_SECRET": internalSecret} {
		if len(value) < minSecretBytes {
			log.Fatalf("%s must be at least %d bytes (got %d)", key, minSecretBytes, len(value))
		}
	}
	if jwtSecret == tokenSecret || jwtSecret == internalSecret || tokenSecret == internalSecret {
		log.Fatal("JWT_SECRET, OPENBANKING_TOKEN_SECRET and OPENBANKING_INTERNAL_SECRET must all differ")
	}

	repo, err := store.Open(required("DATABASE_URL"))
	if err != nil {
		log.Fatal(err)
	}
	defer repo.Close()
	if err := repo.Migrate(ctx); err != nil {
		log.Fatal(err)
	}
	go sweepExpired(ctx, repo)

	server := &httpapi.Server{
		Repo: repo,
		Bank: &bank.HTTP{
			AccountsURL:     strings.TrimRight(env("ACCOUNTS_SERVICE_URL", "http://accounts-service:8080"), "/"),
			TransactionsURL: strings.TrimRight(env("TRANSACTIONS_SERVICE_URL", "http://transactions-service:8080"), "/"),
			// The internal key, not the customer JWT key: tokens minted with it are only
			// accepted by accounts and transactions for allowlisted reads.
			Secret: []byte(internalSecret),
			Client: &http.Client{Timeout: 10 * time.Second, Transport: otelhttp.NewTransport(http.DefaultTransport)},
		},
		Config: httpapi.Config{
			JWTSecret:   []byte(jwtSecret),
			TokenSecret: []byte(tokenSecret),
			AdminIDs:    ids(os.Getenv("OPENBANKING_ADMIN_IDS")),
			PublicURL:   os.Getenv("OPENBANKING_PUBLIC_URL"),
		},
	}

	go func() {
		mux := http.NewServeMux()
		mux.HandleFunc("/api/v1/health", func(w http.ResponseWriter, r *http.Request) {
			ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
			defer cancel()
			if err := repo.Ping(ctx); err != nil {
				http.Error(w, "database unavailable", http.StatusServiceUnavailable)
				return
			}
			w.WriteHeader(http.StatusOK)
		})
		mux.Handle("/metrics", promhttp.Handler())
		port := env("METRICS_PORT", "9097")
		log.Println("openbanking metrics", port)
		log.Fatal(http.ListenAndServe(":"+port, mux))
	}()

	api := &http.Server{
		Addr:              ":" + env("HTTP_PORT", "8097"),
		Handler:           otelhttp.NewHandler(server.Handler(), "openbanking"),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      30 * time.Second,
	}
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = api.Shutdown(sctx)
	}()

	certFile, keyFile := os.Getenv("OPENBANKING_TLS_CERT_FILE"), os.Getenv("OPENBANKING_TLS_KEY_FILE")
	if certFile != "" && keyFile != "" {
		cfg, err := tlsConfig(os.Getenv("OPENBANKING_TLS_CLIENT_CA_FILE"))
		if err != nil {
			log.Fatal(err)
		}
		api.TLSConfig = cfg
		log.Println("openbanking https", api.Addr)
		err = api.ListenAndServeTLS(certFile, keyFile)
		exit(err)
		return
	}
	log.Println("openbanking http", api.Addr)
	exit(api.ListenAndServe())
}

func exit(err error) {
	if err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

// tlsConfig asks for a client certificate and verifies it against the CA bundle
// when one is presented, so mTLS recipients can authenticate by certificate while
// secret-based recipients connect without one.
func tlsConfig(clientCAFile string) (*tls.Config, error) {
	cfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if clientCAFile == "" {
		return cfg, nil
	}
	pem, err := os.ReadFile(clientCAFile)
	if err != nil {
		return nil, err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, errors.New("OPENBANKING_TLS_CLIENT_CA_FILE holds no certificates")
	}
	cfg.ClientCAs = pool
	cfg.ClientAuth = tls.VerifyClientCertIfGiven
	return cfg, nil
}

// sweepExpired persists EXPIRED. Enforcement never depends on it: the consent
// checks compare expires_at with the clock on every request.
func sweepExpired(ctx context.Context, repo *store.Postgres) {
	ticker := time.NewTicker(time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if n, err := repo.ExpireDue(ctx, time.Now().UTC()); err != nil {
				log.Println("openbanking: expire sweep:", err)
			} else if n > 0 {
				log.Println("openbanking: expired consents:", n)
			}
		}
	}
}

func ids(raw string) map[int64]bool {
	values := map[int64]bool{}
	for _, item := range strings.Split(raw, ",") {
		if id, err := strconv.ParseInt(strings.TrimSpace(item), 10, 64); err == nil {
			values[id] = true
		}
	}
	return values
}

func required(key string) string {
	value := os.Getenv(key)
	if value == "" {
		log.Fatalf("%s is required", key)
	}
	return value
}

func env(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}
