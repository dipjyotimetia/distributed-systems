// Package events watches, records and republishes the bank's Kafka topics.
package events

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/twmb/avro"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sasl/plain"
	"github.com/twmb/franz-go/pkg/sr"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

const (
	TransactionEvents = "transaction-events"
	MovementLifecycle = "movement-lifecycle-v1"
	PaymentEvents     = "payment-events.v1"
)

// Topics are every topic in contracts/avro.
var Topics = []string{TransactionEvents, MovementLifecycle, PaymentEvents}

// keep bounds the watcher's memory in continuous traffic.
const keep = 20000

// Event is a decoded record.
type Event struct {
	Topic  string
	Record recording.Kafka
	Fields map[string]any
}

// Field returns a value as text, or "".
func (e Event) Field(name string) string {
	if v := e.Fields[name]; v != nil {
		return fmt.Sprint(v)
	}
	return ""
}

func clientOptions(cfg config.Kafka) ([]kgo.Opt, error) {
	if len(cfg.Brokers) == 0 {
		return nil, errors.New("KAFKA_BROKERS is not set")
	}
	opts := []kgo.Opt{kgo.SeedBrokers(cfg.Brokers...), kgo.ClientID("simulation-client")}
	switch strings.ToUpper(cfg.Mechanism) {
	case "":
	case "PLAIN":
		opts = append(opts, kgo.SASL(plain.Auth{User: cfg.Username, Pass: cfg.Password}.AsMechanism()))
	default:
		return nil, fmt.Errorf("unsupported KAFKA_SASL_MECHANISM %q", cfg.Mechanism)
	}
	return opts, nil
}

func registry(url string) (*sr.Client, error) {
	if url == "" {
		return nil, nil
	}
	return sr.NewClient(sr.URLs(url), sr.HTTPClient(&http.Client{Timeout: 10 * time.Second}))
}

// Watcher follows topics from the moment it starts. It joins no consumer group, so it never
// takes records away from the bank's own consumers.
type Watcher struct {
	client   *kgo.Client
	registry *sr.Client
	recorder *recording.Writer
	stats    *telemetry.Stats
	schemas  map[int]parsedSchema

	mu      sync.Mutex
	events  []Event
	dropped int
	changed chan struct{}
}

type parsedSchema struct {
	text   string
	schema *avro.Schema
}

// Watch starts following topics. It returns once the end of every partition is known, so nothing
// produced after it returns is missed.
func Watch(ctx context.Context, cfg config.Kafka, topics []string, stats *telemetry.Stats, recorder *recording.Writer) (*Watcher, error) {
	opts, err := clientOptions(cfg)
	if err != nil {
		return nil, err
	}
	admin, err := kgo.NewClient(opts...)
	if err != nil {
		return nil, err
	}
	defer admin.Close()
	ends, err := kadm.NewClient(admin).ListEndOffsets(ctx, topics...)
	if err != nil {
		return nil, fmt.Errorf("list Kafka offsets: %w", err)
	}
	partitions := map[string]map[int32]kgo.Offset{}
	ends.Each(func(o kadm.ListedOffset) {
		if o.Err != nil {
			slog.Warn("topic is not available", "topic", o.Topic, "error", o.Err)
			return
		}
		if partitions[o.Topic] == nil {
			partitions[o.Topic] = map[int32]kgo.Offset{}
		}
		partitions[o.Topic][o.Partition] = kgo.NewOffset().At(o.Offset)
	})
	if len(partitions) == 0 {
		return nil, fmt.Errorf("none of the topics %s exist", strings.Join(topics, ", "))
	}
	client, err := kgo.NewClient(append(opts, kgo.ConsumePartitions(partitions))...)
	if err != nil {
		return nil, err
	}
	schemas, err := registry(cfg.SchemaRegistryURL)
	if err != nil {
		client.Close()
		return nil, err
	}
	w := &Watcher{client: client, registry: schemas, recorder: recorder, stats: stats,
		schemas: map[int]parsedSchema{}, changed: make(chan struct{})}
	go w.run()
	return w, nil
}

func (w *Watcher) Close() { w.client.Close() }

func (w *Watcher) run() {
	for {
		fetches := w.client.PollFetches(context.Background())
		if fetches.IsClientClosed() {
			return
		}
		fetches.EachError(func(topic string, partition int32, err error) {
			slog.Warn("kafka fetch failed", "topic", topic, "partition", partition, "error", err)
		})
		fetches.EachRecord(w.add)
	}
}

func (w *Watcher) add(record *kgo.Record) {
	entry := recording.Kafka{Topic: record.Topic, Partition: record.Partition, Offset: record.Offset,
		Key: record.Key, Value: record.Value, Timestamp: record.Timestamp}
	for _, h := range record.Headers {
		entry.Headers = append(entry.Headers, recording.KafkaHeader{Key: h.Key, Value: h.Value})
	}
	fields, schema, err := w.decode(record.Value)
	if err != nil {
		slog.Warn("record cannot be decoded", "topic", record.Topic, "partition", record.Partition, "offset", record.Offset, "error", err)
	}
	entry.Schema, entry.Decoded = schema, fields
	if w.recorder != nil {
		w.recorder.Kafka(entry)
	}
	w.stats.Event(record.Topic)

	w.mu.Lock()
	defer w.mu.Unlock()
	if len(w.events) == keep {
		w.events = append(w.events[:0], w.events[keep/2:]...)
		w.dropped += keep / 2
	}
	w.events = append(w.events, Event{Topic: record.Topic, Record: entry, Fields: fields})
	close(w.changed)
	w.changed = make(chan struct{})
}

func (w *Watcher) decode(value []byte) (fields map[string]any, schemaText string, err error) {
	if len(value) == 0 || value[0] != 0 {
		return fields, "", json.Unmarshal(value, &fields)
	}
	var header sr.ConfluentHeader
	id, payload, err := header.DecodeID(value)
	if err != nil {
		return nil, "", err
	}
	parsed, ok := w.schemas[id]
	if !ok {
		if w.registry == nil {
			return nil, "", errors.New("SCHEMA_REGISTRY_URL is not set")
		}
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		registered, err := w.registry.SchemaByID(ctx, id)
		if err != nil {
			return nil, "", fmt.Errorf("schema %d: %w", id, err)
		}
		compiled, err := avro.Parse(registered.Schema)
		if err != nil {
			return nil, "", fmt.Errorf("schema %d: %w", id, err)
		}
		parsed = parsedSchema{registered.Schema, compiled}
		w.schemas[id] = parsed
	}
	_, err = parsed.schema.Decode(payload, &fields)
	return fields, parsed.text, err
}

// Wait returns the first event on topic that match accepts, whether it has already arrived or
// arrives before the timeout.
func (w *Watcher) Wait(ctx context.Context, topic string, timeout time.Duration, match func(Event) bool) (Event, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	next := 0
	for {
		w.mu.Lock()
		for i := max(next-w.dropped, 0); i < len(w.events); i++ {
			if e := w.events[i]; e.Topic == topic && match(e) {
				w.mu.Unlock()
				return e, nil
			}
		}
		next = w.dropped + len(w.events)
		changed := w.changed
		w.mu.Unlock()
		select {
		case <-changed:
		case <-ctx.Done():
			return Event{}, fmt.Errorf("no matching event on %s within %s", topic, timeout)
		}
	}
}

// Kinds counts events by topic, type and status, which is what two runs of the same traffic share.
func Kinds(events []Event) map[string]int {
	out := map[string]int{}
	for _, e := range events {
		kind := e.Field("transaction_type")
		if kind == "" {
			kind = e.Field("type")
		}
		out[strings.Join([]string{e.Topic, kind, e.Field("status")}, " ")]++
	}
	return out
}

// Seen returns the events watched so far.
func (w *Watcher) Seen() []Event {
	w.mu.Lock()
	defer w.mu.Unlock()
	return slices.Clone(w.events)
}

// Changed is closed when the next record arrives.
func (w *Watcher) Changed() <-chan struct{} {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.changed
}
