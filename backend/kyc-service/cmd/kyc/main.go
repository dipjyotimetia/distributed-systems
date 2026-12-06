package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/gen/kyc/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/auditapi"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/mtls"
	otelsetup "github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/otel"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/rpc"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/store"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/workflow"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/trace"
	sdk "go.temporal.io/sdk/client"
	"go.temporal.io/sdk/contrib/opentelemetry"
	"go.temporal.io/sdk/interceptor"
	"go.temporal.io/sdk/worker"
	"google.golang.org/grpc"
)

// minJWTSecretBytes is the shortest JWT HMAC key accepted (HS256), as in the other Go services.
const minJWTSecretBytes = 32

func main() {
	ctx := context.Background()
	shutdown, err := otelsetup.Init(ctx, "kyc-service")
	if err != nil {
		log.Fatal(err)
	}
	defer func() { _ = shutdown(context.Background()) }()
	// AUDIT_HMAC_KEY keys the audit hash chain. It is a secret that must not be
	// stored in the database, so a database-only compromise cannot forge the chain.
	cases, err := store.Open(env("DATABASE_URL", "postgres://postgres:password@postgres:5432/banking_app?sslmode=disable"), []byte(os.Getenv("AUDIT_HMAC_KEY")))
	if err != nil {
		log.Fatal(err)
	}
	defer cases.Close()
	// KYC_FOUR_EYES_REFERENCES lists document references whose approval needs a
	// second operator. Empty (the default) keeps single-operator decisions.
	cases.FourEyes = approval.ParseRule(os.Getenv("KYC_FOUR_EYES_REFERENCES"))
	if err := cases.Migrate(ctx); err != nil {
		log.Fatal(err)
	}
	if os.Getenv("KYC_MODE") == "worker" {
		runWorker(cases)
		return
	}
	runAPI(cases)
}

func runAPI(cases *store.Store) {
	var temporal sdk.Client
	if address := os.Getenv("TEMPORAL_ADDRESS"); address != "" {
		client, err := sdk.Dial(sdk.Options{HostPort: address, Interceptors: tracingInterceptors()})
		if err != nil {
			log.Println("temporal signal client unavailable:", err)
		} else {
			temporal = client
			defer client.Close()
		}
	}
	option, err := mtls.ServerOption()
	if err != nil {
		log.Fatal(err)
	}
	options := []grpc.ServerOption{grpc.StatsHandler(otelgrpc.NewServerHandler())}
	if option != nil {
		options = append(options, option)
	}
	server := grpc.NewServer(options...)
	allowed := operators()
	// Customer and operator JWTs are verified with JWT_SECRET; there is no default.
	secret := []byte(os.Getenv("JWT_SECRET"))
	if len(secret) < minJWTSecretBytes {
		log.Fatalf("JWT_SECRET must be at least %d bytes", minJWTSecretBytes)
	}
	kycv1.RegisterKycServer(server, &rpc.Server{Store: cases, Secret: secret, Operators: allowed, Temporal: temporal})
	go serveAudit(cases, secret, allowed)
	go func() {
		mux := http.NewServeMux()
		mux.HandleFunc("/api/v1/health", func(w http.ResponseWriter, r *http.Request) {
			ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
			defer cancel()
			if err := cases.Ping(ctx); err != nil {
				http.Error(w, "database unavailable", http.StatusServiceUnavailable)
				return
			}
			w.WriteHeader(http.StatusOK)
		})
		mux.Handle("/metrics", promhttp.Handler())
		log.Println("kyc metrics", env("METRICS_PORT", "9092"))
		log.Fatal(http.ListenAndServe(":"+env("METRICS_PORT", "9092"), mux))
	}()
	lis, err := net.Listen("tcp", ":"+env("GRPC_PORT", "8091"))
	if err != nil {
		log.Fatal(err)
	}
	log.Println("kyc gRPC", lis.Addr())
	log.Fatal(server.Serve(lis))
}

// serveAudit runs the operator audit routes on their own port (KYC_AUDIT_PORT,
// default 9093), over TLS with client certificates when MTLS_ENABLED=true.
func serveAudit(cases *store.Store, secret []byte, allowed map[int64]bool) {
	tlsConfig, err := mtls.HTTPServerConfig()
	if err != nil {
		log.Fatal(err)
	}
	mux := http.NewServeMux()
	auditapi.Handler{Source: cases, Secret: secret, Operators: allowed, Verify: audit.NewCache(10 * time.Second)}.Register(mux)
	server := &http.Server{
		Addr: ":" + env("KYC_AUDIT_PORT", "9093"), Handler: mux, TLSConfig: tlsConfig,
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 60 * time.Second, IdleTimeout: time.Minute,
	}
	log.Println("kyc audit API", server.Addr, "mtls", tlsConfig != nil)
	if tlsConfig != nil {
		log.Fatal(server.ListenAndServeTLS("", ""))
	}
	log.Fatal(server.ListenAndServe())
}

func runWorker(cases *store.Store) {
	// The tracing interceptor on the client covers starts/signals and, because it also
	// implements WorkerInterceptor, the worker's workflows and activities.
	client, err := sdk.Dial(sdk.Options{HostPort: env("TEMPORAL_ADDRESS", "disputes-temporal:7233"), Interceptors: tracingInterceptors()})
	if err != nil {
		log.Fatal(err)
	}
	defer client.Close()
	work := worker.New(client, workflow.TaskQueue, worker.Options{})
	work.RegisterWorkflow(workflow.Review)
	work.RegisterActivity(&workflow.Activities{Store: cases})
	go claim(cases, client)
	log.Fatal(work.Run(worker.InterruptCh()))
}

func claim(cases *store.Store, client sdk.Client) {
	for {
		claimed, err := cases.Claim(context.Background())
		if err != nil {
			log.Println("kyc outbox claim", err)
		}
		for _, item := range claimed {
			id := item.ID
			err := dispatch(client, item)
			if err != nil {
				log.Println("workflow start", id, err)
				if err := cases.Release(context.Background(), id); err != nil {
					log.Println("kyc outbox release", id, err)
				}
				continue
			}
			if err := cases.MarkStarted(context.Background(), id); err != nil {
				// The lease expires and the start is retried; Start treats the
				// existing workflow as success.
				log.Println("kyc outbox mark started", id, err)
			}
		}
		time.Sleep(time.Second)
	}
}

// dispatch starts one review workflow under the trace of the request that queued it, so
// the Temporal spans (and the worker's activity spans) join the original KYC application trace.
func dispatch(client sdk.Client, item store.Claimed) error {
	parent := otel.GetTextMapPropagator().Extract(context.Background(), propagation.MapCarrier{"traceparent": item.TraceParent})
	ctx, span := otel.Tracer("kyc-service").Start(parent, "kyc.outbox dispatch",
		trace.WithSpanKind(trace.SpanKindProducer), trace.WithAttributes(attribute.String("kyc.case_id", item.ID)))
	defer span.End()
	startCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	err := workflow.Start(startCtx, client, item.ID)
	if err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, err.Error())
	}
	return err
}

// tracingInterceptors returns the Temporal OpenTelemetry interceptor, or none if it
// cannot be built (tracing must never stop the service from starting).
func tracingInterceptors() []interceptor.ClientInterceptor {
	tracing, err := opentelemetry.NewTracingInterceptor(opentelemetry.TracerOptions{})
	if err != nil {
		log.Println("temporal tracing interceptor unavailable:", err)
		return nil
	}
	return []interceptor.ClientInterceptor{tracing}
}

func operators() map[int64]bool {
	values := map[int64]bool{}
	for _, item := range strings.Split(os.Getenv("KYC_OPERATOR_IDS"), ",") {
		id, err := strconv.ParseInt(strings.TrimSpace(item), 10, 64)
		if err == nil {
			values[id] = true
		}
	}
	return values
}

func env(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}
