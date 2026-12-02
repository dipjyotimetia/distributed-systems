package main

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	casesmodel "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/postgres"
)

func TestStoreMethodsSurfaceDatabaseErrors(t *testing.T) {
	db, err := sql.Open("pgx", "postgres://nobody@127.0.0.1:1/none?sslmode=disable")
	if err != nil {
		t.Fatal(err)
	}
	db.Close()
	s := postgres.New(db)
	ctx := context.Background()
	actor := audit.Operator(8, "", "")
	if _, err := s.Resolve(ctx, 1, actor, "x", false, nil); err == nil {
		t.Error("Resolve ignored a closed database")
	}
	if _, err := s.ApproveResolution(ctx, 1, actor); err == nil {
		t.Error("ApproveResolution ignored a closed database")
	}
	if _, err := s.RejectResolution(ctx, 1, actor); err == nil {
		t.Error("RejectResolution ignored a closed database")
	}
	if _, err := s.RequestEvidence(ctx, 1, actor, "k", "p"); err == nil {
		t.Error("RequestEvidence ignored a closed database")
	}
	if _, err := s.Audit(ctx, "dispute", "1", 10); err == nil {
		t.Error("Audit ignored a closed database")
	}
	if _, err := s.VerifyAudit(ctx); err == nil {
		t.Error("VerifyAudit ignored a closed database")
	}
}

func TestResolutionCommandsOnMissingAndResolvedDisputes(t *testing.T) {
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
	s := postgres.New(db)
	actor := audit.Operator(8, "", "")
	const missing = int64(1) << 41
	if _, err := s.Resolve(ctx, missing, actor, "x", false, nil); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("resolve missing: %v", err)
	}
	if _, err := s.ApproveResolution(ctx, missing, actor); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("approve missing: %v", err)
	}
	if _, err := s.RejectResolution(ctx, missing, actor); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("reject missing: %v", err)
	}

	c, _, err := s.Create(ctx, 7, time.Now().UnixNano(), "Resolved twice", time.Hour)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id=$1",
			"DELETE FROM disputes.workflow_outbox WHERE case_id=$1",
			"DELETE FROM disputes.cases WHERE id=$1",
		} {
			if _, err := db.ExecContext(ctx, statement, c.ID); err != nil {
				t.Error(err)
			}
		}
	})
	if _, err := s.Resolve(ctx, c.ID, actor, "Final answer", false, nil); err != nil {
		t.Fatal(err)
	}
	// The same resolution is idempotent whoever repeats it; a different one conflicts.
	if _, err := s.Resolve(ctx, c.ID, audit.Operator(12, "", ""), "Final answer", true, nil); err != nil {
		t.Fatalf("idempotent retry: %v", err)
	}
	if _, err := s.Resolve(ctx, c.ID, actor, "Another answer", false, nil); !errors.Is(err, casesmodel.ErrConflict) {
		t.Fatalf("different resolution: %v", err)
	}
	if _, err := s.ApproveResolution(ctx, c.ID, actor); !errors.Is(err, casesmodel.ErrConflict) {
		t.Fatalf("approve resolved: %v", err)
	}
}
