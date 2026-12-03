package integration

import (
	"bytes"
	"context"
	"crypto/md5"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net/http"
	"os/exec"
	"strings"
	"time"

	"microsvc/integration/temporal/openapi/transactions"
)

// movement-lifecycle-v1 is written only by transactions-service CustomerMovements (the
// /api/v1/movements flow): one PENDING event when the intent is accepted, then one POSTED or
// REJECTED event. The legacy deposit, withdraw, create and transfer endpoints publish to
// transaction-events instead, so the ledger scenario submits its own movements here.

const lifecycleTopic = "movement-lifecycle-v1"

// lifecycleCase is one movement the ledger scenario submits through /api/v1/movements.
type lifecycleCase struct {
	Type, Amount, Terminal, Reason string
	FromSource, ToSource           bool // the account is the source or the destination account
}

var lifecycleCases = []lifecycleCase{
	{Type: "DEPOSIT", Amount: "12.50", Terminal: "POSTED", ToSource: true},
	{Type: "WITHDRAWAL", Amount: "5.25", Terminal: "POSTED", FromSource: true},
	{Type: "TRANSFER", Amount: "3.75", Terminal: "POSTED", FromSource: true},
	// Fraud allows withdrawals up to 500, so the ledger itself rejects this one for lack of funds.
	{Type: "WITHDRAWAL", Amount: "400.00", Terminal: "REJECTED", Reason: "INSUFFICIENT_AVAILABLE_FUNDS", FromSource: true},
}

// movementRecord is the observed outcome of one submitted movement.
type movementRecord struct {
	ID, Type, Amount, Status string
	From, To                 int64
}

// movementEventID reproduces CustomerMovements.enqueueLifecycle:
// UUID.nameUUIDFromBytes((movementId + ":" + status).getBytes(UTF_8)).
func movementEventID(movementID, status string) string {
	return nameUUID([]byte(movementID + ":" + status))
}

// nameUUID is java.util.UUID.nameUUIDFromBytes: an MD5 based, version 3 UUID.
func nameUUID(data []byte) string {
	sum := md5.Sum(data)
	sum[6] = sum[6]&0x0f | 0x30
	sum[8] = sum[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", sum[0:4], sum[4:6], sum[6:8], sum[8:10], sum[10:16])
}

// SubmitLifecycleMovements submits each lifecycleCases entry once, replays one submission with its
// Idempotency-Key, and waits for every movement to leave PENDING.
func (a *Activities) SubmitLifecycleMovements(ctx context.Context, input Input, source, destination int64) ([]movementRecord, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return nil, err
	}
	client, err := a.transactionsAPI()
	if err != nil {
		return nil, err
	}
	editor := transactions.RequestEditorFn(bearer(token))
	records := make([]movementRecord, 0, len(lifecycleCases))
	for index, spec := range lifecycleCases {
		record := movementRecord{Type: spec.Type, Amount: spec.Amount}
		intent := transactions.MovementIntent{
			Type:        transactions.MovementIntentType(spec.Type),
			Money:       transactions.MovementMoney{Currency: "USD", Amount: spec.Amount},
			Description: text("Lifecycle event movement"),
		}
		if spec.FromSource || spec.Type == "TRANSFER" {
			record.From = source
			intent.FromAccountId = &source
		}
		if spec.ToSource {
			record.To = source
			intent.ToAccountId = &source
		} else if spec.Type == "TRANSFER" {
			record.To = destination
			intent.ToAccountId = &destination
		}
		params := &transactions.SubmitMovementParams{IdempotencyKey: "lifecycle-" + rand.Text()}
		accepted, err := client.SubmitMovementWithResponse(ctx, params, intent, editor)
		if err != nil {
			return nil, fmt.Errorf("POST /api/v1/movements request failed")
		}
		if accepted.StatusCode() != http.StatusAccepted || accepted.JSON202 == nil {
			return nil, unexpectedStatus(http.MethodPost, "/api/v1/movements", accepted.StatusCode(), http.StatusAccepted)
		}
		record.ID = accepted.JSON202.Id.String()
		if index == 0 {
			replayed, err := client.SubmitMovementWithResponse(ctx, params, intent, editor)
			if err != nil || replayed.StatusCode() != http.StatusAccepted || replayed.JSON202 == nil || replayed.JSON202.Id.String() != record.ID {
				return nil, fmt.Errorf("replaying the Idempotency-Key did not return the accepted movement")
			}
		}
		records = append(records, record)
	}
	deadline := time.Now().Add(30 * time.Second)
	for index := range records {
		for {
			id := transactions.MovementOutcome{}.Id
			if err := id.UnmarshalText([]byte(records[index].ID)); err != nil {
				return nil, fmt.Errorf("movement ID was not a UUID")
			}
			result, err := client.GetMovementWithResponse(ctx, id, editor)
			if err != nil || result.StatusCode() != http.StatusOK || result.JSON200 == nil {
				return nil, fmt.Errorf("GET /api/v1/movements/%s did not return the movement", records[index].ID)
			}
			status := string(result.JSON200.Status)
			if status != string(transactions.PENDING) {
				records[index].Status = status
				if want := lifecycleCases[index]; status != want.Terminal || textValue(result.JSON200.ReasonCode) != want.Reason {
					return nil, fmt.Errorf("movement %d settled as %s (%s), expected %s (%s)", index, status, textValue(result.JSON200.ReasonCode), want.Terminal, want.Reason)
				}
				break
			}
			if time.Now().After(deadline) {
				return nil, fmt.Errorf("movement %d stayed PENDING", index)
			}
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(500 * time.Millisecond):
			}
		}
	}
	return records, nil
}

type lifecycleMoney struct{ Currency, Amount string }

type lifecycleEvent struct {
	SchemaVersion int
	EventID       string `json:"eventId"`
	MovementID    string `json:"movementId"`
	Type, Status  string
	From          json.RawMessage `json:"fromAccountId"`
	To            json.RawMessage `json:"toAccountId"`
	Money         lifecycleMoney
	OccurredAt    string `json:"occurredAt"`
}

type lifecycleRecord struct {
	Partition, Offset, Start, End int
	Key                           string
	Event                         lifecycleEvent
}

// optionalAccount reads an Avro ["null","long"] value rendered as null, a number, or {"long": n}.
func optionalAccount(raw json.RawMessage) (int64, error) {
	if len(bytes.TrimSpace(raw)) == 0 || string(bytes.TrimSpace(raw)) == "null" {
		return 0, nil
	}
	var plain int64
	if json.Unmarshal(raw, &plain) == nil {
		return plain, nil
	}
	var wrapped struct {
		Long int64 `json:"long"`
	}
	if err := json.Unmarshal(raw, &wrapped); err != nil || wrapped.Long == 0 {
		return 0, fmt.Errorf("unreadable account ID %s", raw)
	}
	return wrapped.Long, nil
}

// checkLifecycleEvents validates the rpk output against the movements the scenario submitted.
func checkLifecycleEvents(output []byte, records []movementRecord) (BoundaryEvidence, error) {
	type expectation struct {
		record    movementRecord
		status    string
		seen      bool
		offset    int
		partition int
	}
	expected := make(map[string]*expectation)
	for _, record := range records {
		for _, status := range []string{"PENDING", record.Status} {
			id := movementEventID(record.ID, status)
			if _, duplicate := expected[id]; duplicate {
				return BoundaryEvidence{}, fmt.Errorf("expected event IDs collide for movement %s", record.ID)
			}
			expected[id] = &expectation{record: record, status: status}
		}
	}
	decoder := json.NewDecoder(bytes.NewReader(output))
	partitions := make(map[int][2]int)
	var received []lifecycleRecord
	for decoder.More() {
		var record lifecycleRecord
		if err := decoder.Decode(&record); err != nil {
			return BoundaryEvidence{}, fmt.Errorf("Kafka returned an unreadable lifecycle record")
		}
		received = append(received, record)
		partitions[record.Partition] = [2]int{record.Start, record.End}
	}
	// The scenario owns a fresh topic, so every record on it must be one of the expected events.
	total := 0
	for _, bounds := range partitions {
		total += bounds[1] - bounds[0]
	}
	if len(received) != len(expected) || total != len(expected) {
		return BoundaryEvidence{}, fmt.Errorf("expected %d lifecycle events, read %d from %d topic records", len(expected), len(received), total)
	}
	seenIDs := make(map[string]bool)
	for _, record := range received {
		event := record.Event
		want, found := expected[event.EventID]
		if !found || seenIDs[event.EventID] {
			return BoundaryEvidence{}, fmt.Errorf("unexpected or duplicate lifecycle event ID %s at partition %d offset %d", event.EventID, record.Partition, record.Offset)
		}
		seenIDs[event.EventID] = true
		from, fromErr := optionalAccount(event.From)
		to, toErr := optionalAccount(event.To)
		occurred, timeErr := time.Parse(time.RFC3339Nano, event.OccurredAt)
		if fromErr != nil || toErr != nil || timeErr != nil || !strings.HasSuffix(event.OccurredAt, "Z") || occurred.IsZero() {
			return BoundaryEvidence{}, fmt.Errorf("lifecycle event %s has unreadable accounts or timestamp", event.EventID)
		}
		if event.SchemaVersion != 1 || event.MovementID != want.record.ID || record.Key != want.record.ID ||
			event.Type != want.record.Type || event.Status != want.status ||
			from != want.record.From || to != want.record.To ||
			event.Money != (lifecycleMoney{"USD", want.record.Amount}) {
			return BoundaryEvidence{}, fmt.Errorf("lifecycle event %s did not match its %s %s movement", event.EventID, want.record.Type, want.status)
		}
		want.seen, want.offset, want.partition = true, record.Offset, record.Partition
	}
	for _, record := range records {
		pending := expected[movementEventID(record.ID, "PENDING")]
		terminal := expected[movementEventID(record.ID, record.Status)]
		if !pending.seen || !terminal.seen {
			return BoundaryEvidence{}, fmt.Errorf("movement %s is missing its PENDING or %s event", record.ID, record.Status)
		}
		if pending.partition != terminal.partition || pending.offset >= terminal.offset {
			return BoundaryEvidence{}, fmt.Errorf("movement %s published %s before PENDING", record.ID, record.Status)
		}
	}
	return BoundaryEvidence{"Kafka movement lifecycle",
		"a PENDING event and one POSTED or REJECTED event per submitted movement, each with a distinct deterministic event ID",
		fmt.Sprintf("%d events for %d movements (deposit, withdrawal and transfer posted; one rejected for insufficient funds) on %s matched IDs, accounts and amounts in order; the replayed Idempotency-Key added none",
			len(received), len(records), lifecycleTopic)}, nil
}

// VerifyMovementLifecycleEvents reads movement-lifecycle-v1 from the start through the Schema Registry.
func (a *Activities) VerifyMovementLifecycleEvents(ctx context.Context, records []movementRecord) (BoundaryEvidence, error) {
	count := 2 * len(records)
	probe, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	output, err := exec.CommandContext(probe, "docker", "exec", a.BrokerContainer,
		"rpk", "topic", "consume", lifecycleTopic,
		"-X", "brokers=redpanda:9092",
		"-X", "registry.hosts=redpanda:8081",
		"--use-schema-registry=value",
		"--offset", "start", "--num", fmt.Sprint(count),
		"--format", `{"partition":%p,"offset":%o,"key":"%k","start":%[,"end":%],"event":%v}`).Output()
	if err != nil {
		return BoundaryEvidence{}, fmt.Errorf("%s evidence probe failed", lifecycleTopic)
	}
	return checkLifecycleEvents(output, records)
}
