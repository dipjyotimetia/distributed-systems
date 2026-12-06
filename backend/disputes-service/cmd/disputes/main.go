package main

import (
	researchv1 "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/gen/disputes/research/v1"
	transactionsv1 "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/gen/transactions/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/httpapi"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/mtls"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/postgres"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/telemetry"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/temporal"

	"context"
	"database/sql"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

	_ "github.com/jackc/pgx/v5/stdlib"
	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

func main() {
	os.Exit(execute(os.Args[1:]))
}

func execute(args []string) int {
	if len(args) == 1 && args[0] == "healthcheck" {
		return probeHealth()
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx, os.Getenv("DISPUTES_MODE")); err != nil {
		slog.Error("Disputes process stopped", "error", err)
		return 1
	}
	return 0
}

func probeHealth() int {
	probe := &http.Client{Timeout: 2 * time.Second}
	res, err := probe.Get("http://localhost:8080/api/v1/health")
	if err != nil {
		return 1
	}
	res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return 1
	}
	return 0
}

func run(ctx context.Context, mode string) error {
	dsn := os.Getenv("DATABASE_URL")
	if dsn == "" {
		return errors.New("DATABASE_URL is required")
	}
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		return errors.New("Invalid database configuration")
	}
	defer db.Close()
	startup, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()

	serviceName := "disputes-service"
	if mode == "worker" {
		serviceName = "disputes-worker"
	}
	shutdownTelemetry, err := telemetry.Init(startup, serviceName)
	if err != nil {
		return err
	}
	defer func() {
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = shutdownTelemetry(shutdown)
	}()

	auditKey := []byte(os.Getenv("AUDIT_HMAC_KEY"))
	s, err := postgres.New(db, auditKey)
	if err != nil {
		return err
	}
	switch mode {
	case "worker":
		// Compose starts the worker after the dispute schema and API are ready.
		return temporal.Run(ctx, db, s, serve)
	case "", "api":
		secret := os.Getenv("JWT_SECRET")
		transactionsAddress := os.Getenv("TRANSACTIONS_GRPC_ADDRESS")
		if len(secret) < 32 || transactionsAddress == "" {
			return errors.New("JWT_SECRET of at least 32 bytes and TRANSACTIONS_GRPC_ADDRESS are required")
		}
		// The API performs the audited operator actions, so the audit key is required
		// (the worker opens the store without audit support).
		if len(auditKey) < audit.MinKeyBytes {
			return fmt.Errorf("AUDIT_HMAC_KEY of at least %d bytes is required", audit.MinKeyBytes)
		}
		operators, err := httpapi.OperatorIDs(os.Getenv("DISPUTES_OPERATOR_IDS"))
		if err != nil {
			return err
		}
		delay, err := escalationDelay(os.Getenv("DISPUTES_TEST_ESCALATION_DELAY"))
		if err != nil {
			return err
		}
		policy, err := approval.ParseThreshold(os.Getenv("DISPUTES_FOUR_EYES_THRESHOLD_MINOR"))
		if err != nil {
			return err
		}
		if policy, err = policy.WithCurrency(os.Getenv("DISPUTES_FOUR_EYES_CURRENCY")); err != nil {
			return err
		}
		if _, err := db.ExecContext(startup, "SELECT 1 FROM disputes.cases,disputes.workflow_outbox, disputes.signal_outbox, disputes.audit_events, disputes.audit_chain_head LIMIT 0"); err != nil {
			return fmt.Errorf("check dispute schema: %w", err)
		}
		// transactions-service serves query gRPC (:9095) in plaintext; this client stays plaintext
		// until it supports mTLS. The caller's JWT is forwarded on every call.
		conn, err := grpc.NewClient(transactionsAddress,
			grpc.WithTransportCredentials(insecure.NewCredentials()),
			grpc.WithStatsHandler(otelgrpc.NewClientHandler()),
		)
		if err != nil {
			return err
		}
		defer conn.Close()
		a := httpapi.New(db, s, []byte(secret), operators, httpapi.Query{Client: transactionsv1.NewTransactionQueryClient(conn)}, delay).WithFourEyes(policy)
		if err := serveResearch(ctx, a); err != nil {
			return err
		}
		return serve(ctx, a.Routes())
	default:
		return errors.New("invalid DISPUTES_MODE")
	}
}

func escalationDelay(value string) (time.Duration, error) {
	if value == "" {
		return 24 * time.Hour, nil
	}
	delay, err := time.ParseDuration(value)
	if err != nil || delay <= 0 {
		return 0, errors.New("DISPUTES_TEST_ESCALATION_DELAY must be a positive duration")
	}
	return delay, nil
}

func serveResearch(ctx context.Context, api httpapi.API) error {
	port := os.Getenv("DISPUTES_GRPC_PORT")
	if port == "" {
		port = "9096"
	}
	listener, err := net.Listen("tcp", ":"+port)
	if err != nil {
		return err
	}
	options := []grpc.ServerOption{grpc.StatsHandler(otelgrpc.NewServerHandler())}
	// Mutual TLS with the shared MTLS_* convention (MTLS_ENABLED=true + MTLS_CERT/MTLS_KEY/MTLS_CA,
	// optional MTLS_ALLOWED_CLIENTS). x-internal-token is still required on every call.
	option, err := mtls.ServerOption()
	if err != nil {
		listener.Close()
		return fmt.Errorf("research gRPC mtls: %w", err)
	}
	if option != nil {
		options = append(options, option)
		slog.Info("Dispute research gRPC requires mutual TLS")
	} else {
		slog.Warn("Dispute research gRPC is plaintext (MTLS_ENABLED != true)")
	}
	server := grpc.NewServer(options...)
	researchv1.RegisterDisputeResearchServer(server, httpapi.ResearchServer{API: api})
	go func() {
		<-ctx.Done()
		server.GracefulStop()
	}()
	go func() {
		if err := server.Serve(listener); err != nil {
			slog.Error("Dispute research gRPC stopped", "error", err)
		}
	}()
	return nil
}

func serve(ctx context.Context, mux *http.ServeMux) error {
	handler := otelhttp.NewHandler(mux, "disputes.http", otelhttp.WithFilter(func(r *http.Request) bool {
		return r.URL.Path != "/api/v1/health"
	}))
	server := &http.Server{
		Addr: ":8080", Handler: handler, ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: time.Minute,
	}
	done := make(chan error, 1)
	go func() { done <- server.ListenAndServe() }()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return server.Shutdown(shutdown)
	}
}
