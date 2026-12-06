package consumer

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"sync/atomic"
	"testing"
	"time"

	"github.com/twmb/avro"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sr"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/events"
)

func TestDecodeTransactionAvroRoundTrip(t *testing.T) {
	schema := avro.MustParse(readContract(t, "transaction-event.avsc"))
	accountID := int64(4)
	payload, err := schema.Encode(&events.TransactionEvent{
		TransactionID:   3,
		AccountID:       &accountID,
		UserID:          7,
		Amount:          12.5,
		TransactionType: "DEPOSIT",
		Status:          "COMPLETED",
		Timestamp:       "2026-11-20T09:30:00Z",
	})
	if err != nil {
		t.Fatalf("encode: %v", err)
	}
	var header sr.ConfluentHeader
	wire, err := header.AppendEncode(nil, 42, nil)
	if err != nil {
		t.Fatalf("header: %v", err)
	}
	wire = append(wire, payload...)

	decoder := &AvroDecoder{schemas: map[int]*avro.Schema{42: schema}}
	event, err := decoder.DecodeTransaction(context.Background(), wire)
	if err != nil {
		t.Fatalf("decode: %v", err)
	}
	if event.TransactionID != "3" || event.UserID != "7" || event.Status != "COMPLETED" ||
		event.TransactionType != "DEPOSIT" || event.Amount != 12.5 ||
		event.AccountID == nil || event.AccountID.String() != "4" {
		t.Fatalf("unexpected event: %+v", event)
	}
}

func TestDecodePaymentAvroSettled(t *testing.T) {
	schema := avro.MustParse(readContract(t, "payment-event.avsc"))
	const paymentID = "597a4c24-019f-4ed6-884f-bf7cf8486f65"
	const eventID = "6ebeca05-61f1-4cae-bdd1-bade0e5beccd"
	payload, err := schema.Encode(&events.PaymentEvent{
		Version:     1,
		EventID:     eventID,
		PaymentID:   paymentID,
		CustomerID:  9,
		AmountMinor: 125,
		Currency:    "AUD",
		Status:      "SETTLED",
		OccurredAt:  "2026-11-20T04:32:00Z",
	})
	if err != nil {
		t.Fatalf("encode: %v", err)
	}
	var header sr.ConfluentHeader
	wire, err := header.AppendEncode(nil, 7, nil)
	if err != nil {
		t.Fatalf("header: %v", err)
	}
	wire = append(wire, payload...)

	c := &Consumer{
		paymentTopic: "payment-events.v1",
		avro:         &AvroDecoder{schemas: map[int]*avro.Schema{7: schema}},
	}
	event, err := c.decode(context.Background(), &kgo.Record{
		Topic: c.paymentTopic,
		Key:   []byte(paymentID),
		Value: wire,
	})
	if err != nil || event == nil || event.EventID != eventID || event.PaymentID != paymentID ||
		event.AmountMinor != 125 || event.TransactionType != "OUTBOUND_PAYMENT" {
		t.Fatalf("settled avro payment decode failed: %+v, %v", event, err)
	}
}

func transactionWire(t *testing.T, id int, currency *string) []byte {
	t.Helper()
	schema := avro.MustParse(readContract(t, "transaction-event.avsc"))
	payload, err := schema.Encode(&events.TransactionEvent{
		TransactionID: 3, UserID: 7, Amount: 12.5, TransactionType: "TRANSFER", Status: "COMPLETED",
		Timestamp: "2026-11-20T09:30:00Z", Currency: currency,
	})
	if err != nil {
		t.Fatalf("encode: %v", err)
	}
	var header sr.ConfluentHeader
	wire, err := header.AppendEncode(nil, id, nil)
	if err != nil {
		t.Fatalf("header: %v", err)
	}
	return append(wire, payload...)
}

func TestDecodeTransactionAvroKeepsCurrency(t *testing.T) {
	schema := avro.MustParse(readContract(t, "transaction-event.avsc"))
	decoder := &AvroDecoder{schemas: map[int]*avro.Schema{42: schema}}
	eur := "EUR"
	event, err := decoder.DecodeTransaction(context.Background(), transactionWire(t, 42, &eur))
	if err != nil || event.Currency != "EUR" {
		t.Fatalf("currency lost: %+v %v", event, err)
	}
	event, err = decoder.DecodeTransaction(context.Background(), transactionWire(t, 42, nil))
	if err != nil || event.Currency != "" {
		t.Fatalf("absent currency: %+v %v", event, err)
	}
}

// registry serves the transaction schema as id 42 after failing the first `failures` requests with
// status `code`.
func registry(t *testing.T, code, failures int) (*httptest.Server, *atomic.Int32) {
	t.Helper()
	schema := readContract(t, "transaction-event.avsc")
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if int(calls.Add(1)) <= failures {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(code)
			_, _ = w.Write([]byte(`{"error_code":50001,"message":"unavailable"}`))
			return
		}
		if r.URL.Path != "/schemas/ids/42" {
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error_code":40403,"message":"Schema not found"}`))
			return
		}
		w.Header().Set("Content-Type", "application/vnd.schemaregistry.v1+json")
		body, _ := json.Marshal(map[string]string{"schema": schema})
		_, _ = w.Write(body)
	}))
	t.Cleanup(server.Close)
	return server, &calls
}

func avroConsumer(t *testing.T, url string, store Store, committed *bool) *Consumer {
	t.Helper()
	decoder, err := NewAvroDecoder(url)
	if err != nil {
		t.Fatal(err)
	}
	return &Consumer{
		store: store, avro: decoder, retryDelay: time.Millisecond,
		commitRecords: func(context.Context, ...*kgo.Record) error {
			*committed = true
			return nil
		},
	}
}

func TestRegistryOutageIsRetriedNotQuarantined(t *testing.T) {
	server, calls := registry(t, http.StatusServiceUnavailable, 2)
	store := &quarantineStore{testStore: testStore{inserted: true}}
	var committed bool
	c := avroConsumer(t, server.URL, store, &committed)
	if err := c.process(context.Background(), &kgo.Record{Topic: "transaction-events", Value: transactionWire(t, 42, nil)}); err != nil {
		t.Fatalf("process: %v", err)
	}
	if store.reason != "" || !committed || calls.Load() != 3 {
		t.Fatalf("quarantined %q committed %v calls %d", store.reason, committed, calls.Load())
	}
}

func TestPersistentRegistryOutageLeavesTheRecordUncommitted(t *testing.T) {
	server, _ := registry(t, http.StatusBadGateway, 1000)
	store := &quarantineStore{}
	var committed bool
	c := avroConsumer(t, server.URL, store, &committed)
	err := c.process(context.Background(), &kgo.Record{Topic: "transaction-events", Value: transactionWire(t, 42, nil)})
	if err == nil || !IsRetryable(err) {
		t.Fatalf("expected a retryable error, got %v", err)
	}
	if store.reason != "" || committed {
		t.Fatalf("quarantined %q committed %v", store.reason, committed)
	}
}

func TestUnreachableRegistryIsRetryable(t *testing.T) {
	server, _ := registry(t, http.StatusOK, 0)
	url := server.URL
	server.Close()
	store := &quarantineStore{}
	var committed bool
	c := avroConsumer(t, url, store, &committed)
	err := c.process(context.Background(), &kgo.Record{Topic: "transaction-events", Value: transactionWire(t, 42, nil)})
	if !IsRetryable(err) || store.reason != "" || committed {
		t.Fatalf("err %v quarantined %q committed %v", err, store.reason, committed)
	}
}

func TestUnknownSchemaIDAndBadPayloadAreQuarantined(t *testing.T) {
	server, _ := registry(t, http.StatusOK, 0)
	for name, value := range map[string][]byte{
		"unknown schema id": transactionWire(t, 99, nil),
		"truncated payload": transactionWire(t, 42, nil)[:8],
	} {
		t.Run(name, func(t *testing.T) {
			store := &quarantineStore{}
			var committed bool
			c := avroConsumer(t, server.URL, store, &committed)
			if err := c.process(context.Background(), &kgo.Record{Topic: "transaction-events", Value: value}); err != nil {
				t.Fatalf("process: %v", err)
			}
			if store.reason == "" || !committed {
				t.Fatalf("quarantined %q committed %v", store.reason, committed)
			}
		})
	}
}

func readContract(t *testing.T, name string) string {
	t.Helper()
	_, file, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("caller path unavailable")
	}
	path := filepath.Join(filepath.Dir(file), "..", "..", "..", "..", "contracts", "avro", name)
	body, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read %s: %v", path, err)
	}
	return string(body)
}
