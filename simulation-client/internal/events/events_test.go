package events

import (
	"bytes"
	"slices"
	"testing"
	"time"

	"github.com/twmb/avro"
	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sr"
	"github.com/twmb/franz-go/pkg/sr/srfake"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

const schemaText = `{"type":"record","name":"TransactionEvent","fields":[{"name":"transaction_id","type":"long"},{"name":"transaction_type","type":"string"},{"name":"status","type":"string"}]}`

func broker(t *testing.T, topics ...string) (config.Kafka, *srfake.Registry) {
	t.Helper()
	cluster, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.SeedTopics(1, topics...))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cluster.Close)
	registry := srfake.New()
	t.Cleanup(registry.Close)
	return config.Kafka{Brokers: cluster.ListenAddrs(), SchemaRegistryURL: registry.URL()}, registry
}

func encoded(t *testing.T, id byte, transaction int64, status string) []byte {
	t.Helper()
	schema, err := avro.Parse(schemaText)
	if err != nil {
		t.Fatal(err)
	}
	payload, err := schema.Encode(map[string]any{"transaction_id": transaction, "transaction_type": "TRANSFER", "status": status})
	if err != nil {
		t.Fatal(err)
	}
	return append([]byte{0, 0, 0, 0, id}, payload...)
}

func TestReplayKeepsTheRecordAndTranslatesItsSchema(t *testing.T) {
	cfg, _ := broker(t, TransactionEvents)
	// Another schema takes the first id, so the recorded id 1 would mean the wrong schema here.
	registry, err := sr.NewClient(sr.URLs(cfg.SchemaRegistryURL))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := registry.CreateSchema(t.Context(), "other-value", sr.Schema{Schema: `{"type":"record","name":"Other","fields":[]}`}); err != nil {
		t.Fatal(err)
	}
	watcher, err := Watch(t.Context(), cfg, Topics, telemetry.NewStats(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer watcher.Close()
	publisher, err := NewPublisher(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer publisher.Close()

	poison := []byte("not avro and not json")
	records := []recording.Kafka{
		{Topic: TransactionEvents, Offset: 12, Key: []byte("41"), Value: encoded(t, 1, 41, "HELD"), Schema: schemaText, Headers: []recording.KafkaHeader{{Key: "traceparent", Value: []byte("00-a")}}},
		{Topic: TransactionEvents, Offset: 13, Key: []byte("bad"), Value: poison},
		{Topic: TransactionEvents, Offset: 14, Key: []byte("41"), Value: encoded(t, 1, 41, "COMPLETED"), Schema: schemaText},
		{Topic: PaymentEvents, Value: []byte(`{}`)},
	}
	counts, err := publisher.Publish(t.Context(), records, Options{RunID: "run-1", Topics: []string{TransactionEvents}})
	if err != nil || counts[TransactionEvents] != 3 || len(counts) != 1 {
		t.Fatalf("published %v, %v", counts, err)
	}
	event, err := watcher.Wait(t.Context(), TransactionEvents, 10*time.Second, func(e Event) bool { return e.Field("status") == "COMPLETED" })
	if err != nil {
		t.Fatal(err)
	}
	if event.Field("transaction_id") != "41" {
		t.Errorf("decoded %v", event.Fields)
	}
	seen := watcher.Seen()
	if len(seen) != 3 {
		t.Fatalf("saw %d records, want 3 in order", len(seen))
	}
	if !bytes.Equal(seen[1].Record.Value, poison) {
		t.Errorf("the undecodable record changed to %q", seen[1].Record.Value)
	}
	headers := map[string]string{}
	for _, h := range seen[0].Record.Headers {
		headers[h.Key] = string(h.Value)
	}
	if string(seen[0].Record.Key) != "41" || headers["traceparent"] != "00-a" || headers[ReplayHeader] != "run-1" || headers[ReplayedFromKey] != "transaction-events/0/12" {
		t.Errorf("key %q, headers %v", seen[0].Record.Key, headers)
	}
	if got := seen[0].Record.Value[4]; got == 1 {
		t.Error("the value still has the schema id of the registry it was recorded from")
	}
}

// aiokafka, which the bank's AI worker uses, cannot read snappy without an extra library.
func TestReplayIsNotCompressed(t *testing.T) {
	cfg, _ := broker(t, TransactionEvents)
	publisher, err := NewPublisher(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer publisher.Close()
	records := []recording.Kafka{{Topic: TransactionEvents, Value: []byte(`{"padding":"` + string(bytes.Repeat([]byte("a"), 4000)) + `"}`)}}
	if _, err := publisher.Publish(t.Context(), records, Options{}); err != nil {
		t.Fatal(err)
	}
	reader, err := kgo.NewClient(kgo.SeedBrokers(cfg.Brokers...), kgo.ConsumeTopics(TransactionEvents), kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	for _, record := range reader.PollFetches(t.Context()).Records() {
		if codec := record.Attrs.CompressionType(); codec != 0 {
			t.Errorf("compression type is %d, want none", codec)
		}
	}
}

func TestSuffixedReplayCreatesItsTopicsAndKeepsThePace(t *testing.T) {
	cfg, _ := broker(t, TransactionEvents)
	publisher, err := NewPublisher(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer publisher.Close()
	topic := TransactionEvents + ".replay"
	if err := publisher.EnsureTopics(t.Context(), []string{topic}); err != nil {
		t.Fatal(err)
	}
	started := time.Now()
	counts, err := publisher.Publish(t.Context(), []recording.Kafka{
		{OffsetMs: 5000, Topic: TransactionEvents, Value: []byte(`{}`)},
		{OffsetMs: 5600, Topic: TransactionEvents, Value: []byte(`{}`)},
	}, Options{Suffix: ".replay", Speed: 2})
	if err != nil || counts[topic] != 2 {
		t.Fatalf("published %v, %v", counts, err)
	}
	if took := time.Since(started); took < 300*time.Millisecond || took > 3*time.Second {
		t.Errorf("600 ms at double speed took %s", took)
	}
}

func TestWaitConsumedFollowsOnlyTheTopicsAGroupReads(t *testing.T) {
	cfg, _ := broker(t, TransactionEvents, PaymentEvents)
	publisher, err := NewPublisher(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer publisher.Close()
	topics := []string{TransactionEvents, PaymentEvents}
	if _, err := publisher.Publish(t.Context(), []recording.Kafka{{Topic: TransactionEvents, Value: []byte(`{}`)}, {Topic: PaymentEvents, Value: []byte(`{}`)}}, Options{}); err != nil {
		t.Fatal(err)
	}
	if err := publisher.WaitConsumed(t.Context(), []string{"reader"}, topics, time.Second); err == nil {
		t.Error("a group that has read nothing must be an error")
	}
	reader, err := kgo.NewClient(kgo.SeedBrokers(cfg.Brokers...), kgo.ConsumerGroup("reader"), kgo.ConsumeTopics(TransactionEvents),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()), kgo.DisableAutoCommit())
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	reader.PollFetches(t.Context())
	if err := reader.CommitUncommittedOffsets(t.Context()); err != nil {
		t.Fatal(err)
	}
	if err := publisher.WaitConsumed(t.Context(), []string{"reader"}, topics, 5*time.Second); err != nil {
		t.Error(err)
	}
	if _, err := publisher.Publish(t.Context(), []recording.Kafka{{Topic: TransactionEvents, Value: []byte(`{}`)}}, Options{}); err != nil {
		t.Fatal(err)
	}
	if err := publisher.WaitConsumed(t.Context(), []string{"reader"}, topics, 500*time.Millisecond); err == nil {
		t.Error("a group with unread records must be an error")
	}
}

func TestWatchStartsAtTheEndAndRecords(t *testing.T) {
	cfg, _ := broker(t, TransactionEvents)
	publisher, err := NewPublisher(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer publisher.Close()
	send := func(value string) {
		t.Helper()
		if _, err := publisher.Publish(t.Context(), []recording.Kafka{{Topic: TransactionEvents, Value: []byte(value)}}, Options{}); err != nil {
			t.Fatal(err)
		}
	}
	send(`{"status":"OLD"}`)
	var file bytes.Buffer
	recorder := recording.NewWriter(&file)
	watcher, err := Watch(t.Context(), cfg, Topics, telemetry.NewStats(), recorder)
	if err != nil {
		t.Fatal(err)
	}
	defer watcher.Close()
	send(`{"status":"NEW"}`)
	if _, err := watcher.Wait(t.Context(), TransactionEvents, 10*time.Second, func(e Event) bool { return e.Field("status") == "NEW" }); err != nil {
		t.Fatal(err)
	}
	if slices.ContainsFunc(watcher.Seen(), func(e Event) bool { return e.Field("status") == "OLD" }) {
		t.Error("a record from before the watch was seen")
	}
	if _, records, err := recorder.Flush(); err != nil || records != 1 {
		t.Errorf("recorded %d records, %v", records, err)
	}
	if _, err := watcher.Wait(t.Context(), TransactionEvents, 100*time.Millisecond, func(Event) bool { return false }); err == nil {
		t.Error("a wait that never matches must fail")
	}
	if got := Kinds(watcher.Seen()); got["transaction-events  NEW"] != 1 {
		t.Errorf("kinds are %v", got)
	}
}
