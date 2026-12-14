package consumer

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sasl"
	"github.com/twmb/franz-go/pkg/sasl/plain"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/trace"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/metrics"
)

type kafkaHeaderCarrier []kgo.RecordHeader

func (c kafkaHeaderCarrier) Get(key string) string {
	for _, h := range c {
		if strings.EqualFold(h.Key, key) {
			return string(h.Value)
		}
	}
	return ""
}

func (c kafkaHeaderCarrier) Set(key, value string) {
	// Extract-only carrier; Set is required by TextMapCarrier but unused on consume.
}

func (c kafkaHeaderCarrier) Keys() []string {
	keys := make([]string, 0, len(c))
	for _, h := range c {
		keys = append(keys, h.Key)
	}
	return keys
}

// TransactionEvent mirrors the upstream transaction-events message schema.
// The Java producer sends transaction_id and user_id as JSON numbers and
// account_id as a number or null, so we use json.Number (nullable via pointer).
type TransactionEvent struct {
	TransactionID   json.Number  `json:"transaction_id,omitempty" bson:"transactionid,omitempty"`
	PaymentID       string       `json:"payment_id,omitempty" bson:"paymentid,omitempty"`
	EventID         string       `json:"event_id,omitempty" bson:"eventid,omitempty"`
	Currency        string       `json:"currency,omitempty" bson:"currency,omitempty"`
	AmountMinor     int64        `json:"amount_minor,omitempty" bson:"amountminor,omitempty"`
	AccountID       *json.Number `json:"account_id" bson:"accountid"`
	UserID          json.Number  `json:"user_id" bson:"userid"`
	Amount          float64      `json:"amount" bson:"amount"`
	TransactionType string       `json:"transaction_type" bson:"transactiontype"`
	Status          string       `json:"status" bson:"status"`
	Timestamp       time.Time    `json:"timestamp" bson:"timestamp"`
	// Inbox fields are derived when the notification is read. They are not part of the Kafka document.
	InboxID string     `json:"id,omitempty" bson:"-"`
	Read    bool       `json:"read" bson:"-"`
	ReadAt  *time.Time `json:"read_at,omitempty" bson:"-"`
	// Deliveries is filled when a notification is read. It is not part of the Kafka message.
	Deliveries map[string]ChannelDelivery `json:"deliveries,omitempty" bson:"-"`
}

// ChannelDelivery is one channel's outcome. Lease and due time stay inside the store.
type ChannelDelivery struct {
	State    string `json:"state"`
	Attempts int    `json:"attempts"`
}

// NotificationID is the stable inbox id a customer sends back to mark the row read.
// An event id wins, then a payment id, then the transaction id plus status.
func (e *TransactionEvent) NotificationID() string {
	if e == nil {
		return ""
	}
	switch {
	case e.EventID != "":
		return "event:" + e.EventID
	case e.PaymentID != "":
		return "payment:" + e.PaymentID
	case e.TransactionID.String() != "":
		return "txn:" + e.TransactionID.String() + ":" + e.Status
	default:
		return ""
	}
}

// Store atomically persists events and their delivery intents.
type Store interface {
	Insert(ctx context.Context, evt *TransactionEvent) (inserted bool, err error)
	// Quarantine durably records a poison Kafka record before the offset is committed.
	Quarantine(ctx context.Context, topic string, partition int32, offset int64, key, value []byte, reason string) error
}

// Consumer reads from Kafka into a durable store.
type Consumer struct {
	client        *kgo.Client
	topic         string
	paymentTopic  string
	store         Store
	avro          *AvroDecoder
	commitRecords func(context.Context, ...*kgo.Record) error
	// retryDelay is the first backoff between decode attempts that failed for a retryable reason
	// (default decodeRetryDelay); it doubles per attempt.
	retryDelay time.Duration
}

// decodeAttempts bounds in-place retries of a retryable decode failure. The consumer holds the
// partition (rebalances are blocked while a record is processed), so after these attempts Run returns
// the error without committing; the caller reconnects with backoff and the record is consumed again.
const decodeAttempts = 5

const decodeRetryDelay = 200 * time.Millisecond

type AuthConfig struct {
	Mechanism string
	Username  string
	Password  string
}

func New(brokers []string, topic, groupID string, store Store) *Consumer {
	c, err := NewWithAuth(brokers, topic, groupID, store, AuthConfig{}, "")
	if err != nil {
		panic(err)
	}
	return c
}

func NewWithAuth(brokers []string, topic, groupID string, store Store, auth AuthConfig, paymentTopic string, schemaRegistryURLs ...string) (*Consumer, error) {
	topics := []string{topic}
	if paymentTopic != "" {
		if paymentTopic == topic {
			return nil, fmt.Errorf("payment events require a separate Kafka topic")
		}
		topics = append(topics, paymentTopic)
	}
	opts := []kgo.Opt{
		kgo.SeedBrokers(brokers...),
		kgo.ConsumeTopics(topics...),
		kgo.ConsumerGroup(groupID),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
		kgo.FetchMinBytes(1),
		kgo.FetchMaxBytes(10_000_000),
		kgo.DisableAutoCommit(),
		kgo.BlockRebalanceOnPoll(),
	}
	if auth.Mechanism != "" {
		mechanism, err := saslMechanism(auth)
		if err != nil {
			return nil, err
		}
		opts = append(opts, kgo.SASL(mechanism))
	}

	client, err := kgo.NewClient(opts...)
	if err != nil {
		return nil, fmt.Errorf("configure Kafka consumer: %w", err)
	}
	var decoder *AvroDecoder
	if len(schemaRegistryURLs) > 0 && schemaRegistryURLs[0] != "" {
		decoder, err = NewAvroDecoder(schemaRegistryURLs...)
		if err != nil {
			client.Close()
			return nil, err
		}
	}
	c := &Consumer{
		client:       client,
		topic:        topic,
		paymentTopic: paymentTopic,
		store:        store,
		avro:         decoder,
	}
	c.commitRecords = client.CommitRecords
	return c, nil
}

func saslMechanism(auth AuthConfig) (sasl.Mechanism, error) {
	switch strings.ToUpper(auth.Mechanism) {
	case "PLAIN":
		if auth.Username == "" || auth.Password == "" {
			return nil, fmt.Errorf("KAFKA_SASL_USERNAME and KAFKA_SASL_PASSWORD are required for PLAIN")
		}
		return plain.Auth{User: auth.Username, Pass: auth.Password}.AsMechanism(), nil
	default:
		return nil, fmt.Errorf("unsupported Kafka SASL mechanism %q", auth.Mechanism)
	}
}

// Run blocks, consuming messages until ctx is cancelled.
func (c *Consumer) Run(ctx context.Context) error {
	if c.store == nil {
		return fmt.Errorf("notification event store is required")
	}
	log.Printf("kafka consumer started (topic=%s)", c.topic)
	for {
		fetches := c.client.PollRecords(ctx, 1)
		err := fetches.Err()
		if err == nil {
			fetches.EachRecord(func(record *kgo.Record) {
				err = c.process(ctx, record)
			})
		}
		c.client.AllowRebalance()
		if ctx.Err() != nil {
			return nil
		}
		if err != nil {
			metrics.ConsumeErrors.Inc()
			return err
		}
	}
}

func (c *Consumer) process(ctx context.Context, message *kgo.Record) error {
	ctx = otel.GetTextMapPropagator().Extract(ctx, kafkaHeaderCarrier(message.Headers))
	ctx, span := otel.Tracer("notification-service").Start(ctx, "notification.kafka.consume",
		trace.WithSpanKind(trace.SpanKindConsumer),
		trace.WithAttributes(
			attribute.String("messaging.system", "kafka"),
			attribute.String("messaging.destination.name", message.Topic),
			attribute.Int("messaging.kafka.partition", int(message.Partition)),
			attribute.Int64("messaging.kafka.offset", message.Offset),
		),
	)
	defer span.End()

	event, err := c.decodeWithRetry(ctx, message)
	if err != nil && IsRetryable(err) {
		// Not the record's fault (e.g. Schema Registry unreachable): neither quarantine nor commit.
		metrics.ConsumeErrors.Inc()
		span.RecordError(err)
		span.SetStatus(codes.Error, "decode dependency unavailable")
		return fmt.Errorf("decode notification event (partition=%d offset=%d), will retry: %w", message.Partition, message.Offset, err)
	}
	if err != nil {
		metrics.ConsumeErrors.Inc()
		span.RecordError(err)
		span.SetStatus(codes.Error, "invalid notification event")
		log.Printf("invalid notification event (partition=%d offset=%d): %v", message.Partition, message.Offset, err)
		quarantineCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		if qerr := c.store.Quarantine(quarantineCtx, message.Topic, message.Partition, message.Offset, message.Key, message.Value, err.Error()); qerr != nil {
			span.RecordError(qerr)
			return fmt.Errorf("quarantine invalid notification event: %w", qerr)
		}
		metrics.EventsQuarantined.Inc()
	} else if event != nil {
		if err := c.deliver(ctx, event); err != nil {
			span.RecordError(err)
			span.SetStatus(codes.Error, "deliver failed")
			return err
		}
	}
	if err := c.commitRecords(ctx, message); err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, "commit failed")
		return fmt.Errorf("commit transaction event offset: %w", err)
	}
	return nil
}

// decodeWithRetry retries retryable decode failures with exponential backoff. Other errors (real
// parse or validation failures) and successes return at once.
func (c *Consumer) decodeWithRetry(ctx context.Context, message *kgo.Record) (*TransactionEvent, error) {
	delay := c.retryDelay
	if delay <= 0 {
		delay = decodeRetryDelay
	}
	for attempt := 1; ; attempt++ {
		event, err := c.decode(ctx, message)
		if err == nil || !IsRetryable(err) || attempt >= decodeAttempts {
			return event, err
		}
		log.Printf("notification event decode failed (attempt %d/%d), retrying in %s: %v", attempt, decodeAttempts, delay, err)
		select {
		case <-ctx.Done():
			return nil, retryable(ctx.Err())
		case <-time.After(delay):
		}
		delay *= 2
	}
}

var paymentIDPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

func (c *Consumer) decode(ctx context.Context, message *kgo.Record) (*TransactionEvent, error) {
	if c.paymentTopic != "" && message.Topic == c.paymentTopic {
		return c.decodePayment(ctx, message)
	}
	if c.avro != nil && isConfluentAvro(message.Value) {
		return c.avro.DecodeTransaction(ctx, message.Value)
	}
	var event TransactionEvent
	if err := json.Unmarshal(message.Value, &event); err != nil || event.TransactionID == "" || event.Status == "" {
		return nil, fmt.Errorf("invalid transaction event")
	}
	return &event, nil
}

func (c *Consumer) decodePayment(ctx context.Context, message *kgo.Record) (*TransactionEvent, error) {
	var (
		version     int
		eventID     string
		paymentID   string
		customerID  int64
		amountMinor int64
		currency    string
		status      string
		occurredAt  time.Time
	)
	if c.avro != nil && isConfluentAvro(message.Value) {
		raw, err := c.avro.DecodePayment(ctx, message.Value)
		if err != nil {
			return nil, err
		}
		occurredAt, err = parseAvroTime(raw.OccurredAt)
		if err != nil {
			return nil, err
		}
		version = int(raw.Version)
		eventID = raw.EventID
		paymentID = raw.PaymentID
		customerID = raw.CustomerID
		amountMinor = raw.AmountMinor
		currency = raw.Currency
		status = raw.Status
	} else {
		var payment struct {
			Version     int
			EventID     string
			PaymentID   string
			CustomerID  int64
			AmountMinor int64
			Currency    string
			Status      string
			OccurredAt  time.Time
		}
		if err := json.Unmarshal(message.Value, &payment); err != nil {
			return nil, err
		}
		version = payment.Version
		eventID = payment.EventID
		paymentID = payment.PaymentID
		customerID = payment.CustomerID
		amountMinor = payment.AmountMinor
		currency = payment.Currency
		status = payment.Status
		occurredAt = payment.OccurredAt
	}
	if version != 1 || !paymentIDPattern.MatchString(eventID) ||
		!paymentIDPattern.MatchString(paymentID) || string(message.Key) != paymentID ||
		customerID < 1 || amountMinor < 1 || amountMinor > 999999999999 ||
		currency != "AUD" || occurredAt.IsZero() {
		return nil, fmt.Errorf("invalid payment event")
	}
	switch status {
	case "SCHEDULED", "PENDING", "SUBMITTED", "ACCEPTED", "REJECTED", "REVIEW_REQUIRED":
		// Only a settled payment notifies the customer. A future-dated pain.001
		// payment is published as SCHEDULED until its execution date releases it
		// to PENDING, and is skipped like PENDING rather than quarantined.
		return nil, nil
	case "SETTLED":
		return &TransactionEvent{
			PaymentID: paymentID, EventID: eventID, Currency: currency,
			UserID: json.Number(strconv.FormatInt(customerID, 10)), AmountMinor: amountMinor,
			Amount: float64(amountMinor) / 100, TransactionType: "OUTBOUND_PAYMENT",
			Status: status, Timestamp: occurredAt,
		}, nil
	default:
		return nil, fmt.Errorf("unknown payment status")
	}
}

func (c *Consumer) deliver(ctx context.Context, event *TransactionEvent) error {
	persistCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	inserted, err := c.store.Insert(persistCtx, event)
	if err != nil {
		return fmt.Errorf("persist transaction event: %w", err)
	}
	if !inserted {
		return nil
	}
	metrics.EventsConsumed.WithLabelValues(event.TransactionType, event.Status).Inc()
	return nil
}

// Close shuts the Kafka client.
func (c *Consumer) Close() error {
	c.client.CloseAllowingRebalance()
	return nil
}
