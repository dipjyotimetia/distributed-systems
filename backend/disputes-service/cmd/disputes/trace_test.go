package main

import (
	"context"
	"database/sql"
	"os"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/temporal"
	"go.opentelemetry.io/otel/trace"
	"go.temporal.io/sdk/client"
)

// A dispute's workflow is started inside the trace of the request that opened it: the
// outbox row keeps the request's traceparent and the dispatcher uses it as the parent.
func TestDispatchContinuesTheOpeningTrace(t *testing.T) {
	dsn := os.Getenv("DISPUTES_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("DISPUTES_TEST_DATABASE_URL is required for PostgreSQL tests")
	}
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() }) // runs after the row cleanup below (LIFO)
	migrateTestDatabase(t, db)
	s := mustStore(t, db)
	transfer := time.Now().UnixNano()
	t.Cleanup(func() {
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id=$1)",
			"DELETE FROM disputes.workflow_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id=$1)",
			"DELETE FROM disputes.cases WHERE transfer_id=$1",
		} {
			if _, err := db.Exec(statement, transfer); err != nil {
				t.Error(err)
			}
		}
	})

	request := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID:    trace.TraceID{0xd1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16},
		SpanID:     trace.SpanID{0xd2, 2, 3, 4, 5, 6, 7, 8},
		TraceFlags: trace.FlagsSampled,
	})
	c, created, err := s.Create(trace.ContextWithSpanContext(context.Background(), request), 7, transfer, "Traced case", time.Hour, nil, "")
	if err != nil || !created {
		t.Fatal(err, created)
	}

	seen := map[int64]trace.TraceID{}
	starter := workflowStartFunc(func(ctx context.Context, _ client.StartWorkflowOptions, _ interface{}, args ...interface{}) (client.WorkflowRun, error) {
		if input, ok := args[0].(interface{ GetCaseId() int64 }); ok {
			seen[input.GetCaseId()] = trace.SpanContextFromContext(ctx).TraceID()
		}
		return nil, nil
	})
	if err := temporal.Dispatch(context.Background(), db, starter); err != nil {
		t.Fatal(err)
	}
	if got, ok := seen[c.ID]; !ok || got != request.TraceID() {
		t.Fatalf("workflow start trace = %v (started: %v), want %v", got, ok, request.TraceID())
	}
}
