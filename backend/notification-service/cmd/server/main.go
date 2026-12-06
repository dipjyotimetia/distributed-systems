package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/api"
	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
	otelsetup "github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/otel"
	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/store"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

// minJWTSecretBytes is the shortest JWT HMAC key accepted (HS256), as in the other Go services.
const minJWTSecretBytes = 32

func main() {
	port := envOrDefault("HTTP_PORT", "8080")
	brokers := strings.Split(envOrDefault("KAFKA_BROKERS", "banking-kafka:9092"), ",")
	topic := envOrDefault("KAFKA_TOPIC", "transaction-events")
	mongoURI := envOrDefault("MONGO_URI", "mongodb://banking-mongodb:27017")
	kafkaAuth := consumer.AuthConfig{
		Mechanism: os.Getenv("KAFKA_SASL_MECHANISM"),
		Username:  os.Getenv("KAFKA_SASL_USERNAME"),
		Password:  os.Getenv("KAFKA_SASL_PASSWORD"),
	}

	// Every notification read is authenticated with JWT_SECRET; there is no default.
	jwtSecret := os.Getenv("JWT_SECRET")
	if len(jwtSecret) < minJWTSecretBytes {
		log.Fatalf("JWT_SECRET must be at least %d bytes", minJWTSecretBytes)
	}

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer cancel()

	shutdown, err := otelsetup.Init(ctx, "notification-service")
	if err != nil {
		log.Fatalf("otel init: %v", err)
	}
	defer func() { _ = shutdown(context.Background()) }()

	mongoStore, err := store.NewMongoStore(ctx, mongoURI, "notifications", "events")
	if err != nil {
		log.Fatalf("MongoDB startup failed: %v", err)
	}

	go mongoStore.RunDeliveries(ctx)

	paymentTopic := os.Getenv("PAYMENT_KAFKA_TOPIC")
	schemaRegistry := envOrDefault("SCHEMA_REGISTRY_URL", "http://banking-kafka:8081")
	newConsumer := func() (*consumer.Consumer, error) {
		return consumer.NewWithAuth(brokers, topic, "notification-service", mongoStore, kafkaAuth, paymentTopic, schemaRegistry)
	}
	c, err := newConsumer()
	if err != nil {
		log.Fatalf("Kafka configuration error: %v", err)
	}
	go func(c *consumer.Consumer) {
		// Reconnect with exponential backoff (1s..30s), reset after a run that lasted a while. An
		// uncommitted record (for example, Schema Registry was unreachable) is consumed again.
		backoff := time.Second
		for {
			started := time.Now()
			runErr := c.Run(ctx)
			c.Close()
			if runErr == nil || ctx.Err() != nil {
				return
			}
			if time.Since(started) > time.Minute {
				backoff = time.Second
			}
			log.Printf("Kafka consumer stopped, reconnecting in %s: %v", backoff, runErr)
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
			}
			backoff = min(backoff*2, 30*time.Second)
			next, err := newConsumer()
			if err != nil {
				log.Fatalf("Kafka configuration error: %v", err)
			}
			c = next
		}
	}(c)

	handler := api.NewHandler(mongoStore, []byte(jwtSecret))
	srv := &http.Server{
		Addr: ":" + port,
		Handler: otelhttp.NewHandler(handler, "notification.http", otelhttp.WithFilter(func(r *http.Request) bool {
			return r.URL.Path != "/metrics" && r.URL.Path != "/api/v1/notifications/health"
		})),
	}

	go func() {
		<-ctx.Done()
		log.Println("shutting down HTTP server")
		srv.Shutdown(context.Background())
	}()

	log.Printf("HTTP server listening on :%s", port)
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("HTTP server error: %v", err)
	}
}

func envOrDefault(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}
