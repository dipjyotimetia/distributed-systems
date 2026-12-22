package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/prometheus/client_golang/prometheus/promhttp"
	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
	"google.golang.org/grpc"
	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/keepalive"

	"github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/fraud"
	"github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/mtls"
	otelsetup "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/otel"

	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
)

func main() {
	port := envOrDefault("GRPC_PORT", "8080")
	metricsPort := envOrDefault("METRICS_PORT", "9091")

	shutdown, err := otelsetup.Init(context.Background(), "fraud-service")
	if err != nil {
		log.Fatalf("otel init: %v", err)
	}
	defer func() { _ = shutdown(context.Background()) }()

	go serveMetrics(metricsPort)

	lis, err := net.Listen("tcp", ":"+port)
	if err != nil {
		log.Fatalf("failed to listen on :%s: %v", port, err)
	}

	// ebpf observability: force connections to recycle after 1 minute so nettap can observe the connection
	// start and allow rrpairs to be correctly identified and parsed
	options := []grpc.ServerOption{
		grpc.StatsHandler(otelgrpc.NewServerHandler()),
		grpc.KeepaliveParams(keepalive.ServerParameters{
			MaxConnectionAge:      1 * time.Minute,
			MaxConnectionAgeGrace: 5 * time.Second,
		}),
	}
	option, err := mtls.ServerOption()
	if err != nil {
		log.Fatalf("mtls: %v", err)
	}
	if option != nil {
		options = append(options, option)
		log.Printf("fraud-service: mutual TLS required for gRPC clients")
	} else {
		log.Printf("fraud-service: WARNING mutual TLS disabled (MTLS_ENABLED != true); gRPC is unauthenticated")
	}
	srv := grpc.NewServer(options...)
	limits, err := fraud.LimitsFromEnv()
	if err != nil {
		log.Fatalf("fraud limits: %v", err)
	}
	vendors := fraud.VendorsFromEnv()
	if len(vendors) == 0 {
		log.Printf("fraud-service: no external vendors configured; scoring on rules only")
	} else {
		log.Printf("fraud-service: external vendors %v", vendors.Names())
	}
	fraudv1.RegisterFraudCheckerServer(srv, &fraud.Checker{Vendors: vendors, Limits: limits})
	healthServer := health.NewServer()
	healthServer.SetServingStatus("", healthpb.HealthCheckResponse_SERVING)
	healthServer.SetServingStatus(fraudv1.FraudChecker_ServiceDesc.ServiceName, healthpb.HealthCheckResponse_SERVING)
	healthpb.RegisterHealthServer(srv, healthServer)

	// Graceful stop on SIGTERM/SIGINT: report NOT_SERVING, finish in-flight checks, then stop.
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	go func() {
		<-ctx.Done()
		log.Printf("fraud-service: shutting down")
		healthServer.Shutdown()
		done := make(chan struct{})
		go func() {
			srv.GracefulStop()
			close(done)
		}()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			srv.Stop()
		}
	}()

	log.Printf("fraud-service listening on :%s", port)
	if err := srv.Serve(lis); err != nil {
		log.Fatalf("server exited: %v", err)
	}
}

// serveMetrics exposes Prometheus metrics on a dedicated HTTP port so the
// gRPC port stays protocol-pure.
func serveMetrics(port string) {
	mux := http.NewServeMux()
	mux.Handle("/metrics", promhttp.Handler())
	log.Printf("fraud-service metrics on :%s/metrics", port)
	if err := http.ListenAndServe(":"+port, mux); err != nil {
		log.Printf("metrics server stopped: %v", err)
	}
}

func envOrDefault(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}
