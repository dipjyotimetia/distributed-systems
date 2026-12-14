package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/httpapi"
)

func TestCustomerWithdrawsOpenDispute(t *testing.T) {
	dsn := os.Getenv("DISPUTES_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("DISPUTES_TEST_DATABASE_URL is required for PostgreSQL tests")
	}
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	migrateTestDatabase(t, db)
	store := mustStore(t, db)
	transfer := time.Now().UnixNano()
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", dsn)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		ctx := context.Background()
		_, err = cleanup.ExecContext(ctx, `DELETE FROM disputes.workflow_outbox WHERE case_id IN
			(SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)`, transfer, transfer+2)
		if err == nil {
			_, err = cleanup.ExecContext(ctx, "DELETE FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2", transfer, transfer+2)
		}
		if err != nil {
			t.Error(err)
		}
	})

	opened, created, err := store.Create(ctx, 7, transfer, "Unrecognised transfer", time.Hour, nil, "")
	if err != nil || !created || opened.Status != "OPEN" {
		t.Fatalf("create %+v created=%v err=%v", opened, created, err)
	}
	routes := httpapi.New(db, store, testKey, nil, nil, time.Hour).Routes()
	customer := signed(t, "7")

	withdrawn := call(routes, "POST", fmt.Sprintf("/api/v1/disputes/%d/withdraw", opened.ID), customer, "")
	expect(t, withdrawn, 200)
	body := parse[cases.Case](t, withdrawn)
	if body.Status != "WITHDRAWN" || body.InvestigationStage != "CLOSED" || body.Resolution == nil || *body.Resolution != "Withdrawn by the customer" {
		t.Fatalf("withdrawn %+v", body)
	}
	var signals int
	if err := db.QueryRowContext(ctx, "SELECT count(*) FROM disputes.signal_outbox WHERE case_id=$1", opened.ID).Scan(&signals); err != nil || signals != 1 {
		t.Fatalf("signals=%d err=%v", signals, err)
	}
	resolved, _, err := store.Advance(ctx, opened.ID)
	if err != nil || !resolved {
		t.Fatalf("advance resolved=%v err=%v", resolved, err)
	}

	again := call(routes, "POST", fmt.Sprintf("/api/v1/disputes/%d/withdraw", opened.ID), customer, "")
	expect(t, again, 200)
	if parse[cases.Case](t, again).Status != "WITHDRAWN" {
		t.Fatalf("repeat %s", again.Body)
	}
	if err := db.QueryRowContext(ctx, "SELECT count(*) FROM disputes.signal_outbox WHERE case_id=$1", opened.ID).Scan(&signals); err != nil || signals != 1 {
		t.Fatalf("repeat signals=%d err=%v", signals, err)
	}

	expect(t, call(routes, "POST", fmt.Sprintf("/api/v1/disputes/%d/withdraw", opened.ID), signed(t, "9"), ""), 404)

	escalated, _, err := store.Create(ctx, 7, transfer+1, "Already with an operator", time.Hour, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Escalate(ctx, escalated.ID); err != nil {
		t.Fatal(err)
	}
	expect(t, call(routes, "POST", fmt.Sprintf("/api/v1/disputes/%d/withdraw", escalated.ID), customer, ""), 409)

	pending, _, err := store.Create(ctx, 7, transfer+2, "Waiting on a second operator", time.Hour, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.ExecContext(ctx, "UPDATE disputes.cases SET pending_resolution='Refund' WHERE id=$1", pending.ID); err != nil {
		t.Fatal(err)
	}
	held, err := store.Withdraw(ctx, 7, pending.ID)
	if !errors.Is(err, cases.ErrConflict) || held.Status == "WITHDRAWN" {
		t.Fatalf("pending withdraw %+v err=%v", held, err)
	}
}

// A withdrawn dispute is terminal for operators too: resolving it, proposing a
// four-eyes resolution, and approving or rejecting a proposal all conflict, so no
// pending resolution is left that could never be approved.
func TestOperatorsCannotResolveAWithdrawnDispute(t *testing.T) {
	dsn := os.Getenv("DISPUTES_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("DISPUTES_TEST_DATABASE_URL is required for PostgreSQL tests")
	}
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	ctx := context.Background()
	migrateTestDatabase(t, db)
	store := mustStore(t, db)
	opened, _, err := store.Create(ctx, 7, time.Now().UnixNano(), "Changed my mind", time.Hour, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id=$1",
			"DELETE FROM disputes.workflow_outbox WHERE case_id=$1",
			"DELETE FROM disputes.cases WHERE id=$1",
		} {
			if _, err := db.ExecContext(ctx, statement, opened.ID); err != nil {
				t.Error(err)
			}
		}
	})
	if _, err := store.Withdraw(ctx, 7, opened.ID); err != nil {
		t.Fatal(err)
	}
	proposer, approver := audit.Operator(8, "", ""), audit.Operator(9, "", "")
	if _, err := store.Resolve(ctx, opened.ID, proposer, "Refund", true, nil); !errors.Is(err, cases.ErrConflict) {
		t.Fatalf("four-eyes proposal on a withdrawn case: %v", err)
	}
	if _, err := store.Resolve(ctx, opened.ID, proposer, "Refund", false, nil); !errors.Is(err, cases.ErrConflict) {
		t.Fatalf("resolve a withdrawn case: %v", err)
	}
	if _, err := store.Resolve(ctx, opened.ID, proposer, "Withdrawn by the customer", false, nil); !errors.Is(err, cases.ErrConflict) {
		t.Fatalf("resolve a withdrawn case with its own text: %v", err)
	}
	var pending sql.NullString
	var status string
	if err := db.QueryRowContext(ctx, "SELECT status, pending_resolution FROM disputes.cases WHERE id=$1", opened.ID).Scan(&status, &pending); err != nil {
		t.Fatal(err)
	}
	if status != "WITHDRAWN" || pending.Valid {
		t.Fatalf("status=%s pending=%v", status, pending)
	}
	// A proposal left on a withdrawn case (written before this check existed) is not actionable.
	if _, err := db.ExecContext(ctx, "UPDATE disputes.cases SET pending_resolution='Refund', pending_by=8, pending_at=now() WHERE id=$1", opened.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.ApproveResolution(ctx, opened.ID, approver); !errors.Is(err, cases.ErrConflict) {
		t.Fatalf("approve on a withdrawn case: %v", err)
	}
	if _, err := store.RejectResolution(ctx, opened.ID, approver); !errors.Is(err, cases.ErrConflict) {
		t.Fatalf("reject on a withdrawn case: %v", err)
	}
	if err := db.QueryRowContext(ctx, "SELECT status FROM disputes.cases WHERE id=$1", opened.ID).Scan(&status); err != nil || status != "WITHDRAWN" {
		t.Fatalf("status=%s err=%v", status, err)
	}
}
