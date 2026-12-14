package main

import (
	"context"
	"database/sql"
	"os"
	"testing"
	"time"
)

// TestReasonCodeRoundTrip stores a dispute reason code and reads it back through
// every store path that scans a case.
func TestReasonCodeRoundTrip(t *testing.T) {
	dsn := os.Getenv("DISPUTES_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("DISPUTES_TEST_DATABASE_URL is required for PostgreSQL tests")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	migrateTestDatabase(t, db)
	s := mustStore(t, db)
	base := time.Now().UnixNano()
	defer func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		for _, statement := range []string{
			"DELETE FROM disputes.workflow_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2",
		} {
			if _, err := db.ExecContext(cleanup, statement, base, base+10); err != nil {
				t.Error(err)
			}
		}
	}()

	created, isNew, err := s.Create(ctx, 7, base, "Charged twice", time.Hour, nil, "DUPLICATE")
	if err != nil || !isNew || created.ReasonCode != "DUPLICATE" {
		t.Fatalf("create with reason code: %+v, %v, %v", created, isNew, err)
	}
	byTransfer, err := s.ByTransfer(ctx, 7, base)
	if err != nil || byTransfer.ID != created.ID || byTransfer.ReasonCode != "DUPLICATE" {
		t.Fatalf("by transfer: %+v, %v", byTransfer, err)
	}
	byID, err := s.ByID(ctx, 7, created.ID)
	if err != nil || byID.ReasonCode != "DUPLICATE" {
		t.Fatalf("by id: %+v, %v", byID, err)
	}
	replayed, isNew, err := s.Create(ctx, 7, base, "Charged twice", time.Hour, nil, "OTHER")
	if err != nil || isNew || replayed.ID != created.ID || replayed.ReasonCode != "DUPLICATE" {
		t.Fatalf("refiling changed the original case: %+v, %v, %v", replayed, isNew, err)
	}

	blank, _, err := s.Create(ctx, 7, base+1, "No code", time.Hour, nil, "")
	if err != nil || blank.ReasonCode != "" {
		t.Fatalf("create without reason code: %+v, %v", blank, err)
	}
	if _, _, err := s.Create(ctx, 7, base+2, "Bad code", time.Hour, nil, "BOGUS"); err == nil {
		t.Fatal("database accepted an unknown reason code")
	}
}
