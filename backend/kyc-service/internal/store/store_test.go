package store

import (
	"context"
	"os"
	"testing"
)

func TestApplyAndDecision(t *testing.T) {
	url := os.Getenv("KYC_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("KYC_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := Open(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err = db.db.ExecContext(ctx, `DELETE FROM kyc.pending_approvals; DELETE FROM kyc.decisions; DELETE FROM kyc.outbox; DELETE FROM kyc.cases`); err != nil {
		t.Fatal(err)
	}
	first, err := db.Apply(ctx, 42, "Ada", "REVIEW")
	if err != nil || first.Status != "PENDING" {
		t.Fatal(err, first)
	}
	again, err := db.Apply(ctx, 42, "Ada", "REVIEW")
	if err != nil || again.ID != first.ID {
		t.Fatal(err, again.ID, first.ID)
	}
	decided, err := db.RecordDecision(ctx, first.ID, true, operator(8))
	if err != nil || decided.Case.Status != "APPROVED" || !decided.Final {
		t.Fatal(err, decided.Case.Status)
	}
	latest, err := db.Latest(ctx, 42)
	if err != nil || latest.Status != "APPROVED" {
		t.Fatal(err, latest.Status)
	}
}

func TestClaimLeasesUntilStarted(t *testing.T) {
	url := os.Getenv("KYC_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("KYC_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := Open(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err = db.db.ExecContext(ctx, `DELETE FROM kyc.pending_approvals; DELETE FROM kyc.decisions; DELETE FROM kyc.outbox; DELETE FROM kyc.cases`); err != nil {
		t.Fatal(err)
	}
	item, err := db.Apply(ctx, 7, "Grace", "REVIEW")
	if err != nil {
		t.Fatal(err)
	}
	claimed, err := db.Claim(ctx)
	if err != nil || len(claimed) != 1 || claimed[0] != item.ID {
		t.Fatal(err, claimed)
	}
	if again, err := db.Claim(ctx); err != nil || len(again) != 0 {
		t.Fatal("leased row was claimed twice", err, again)
	}
	// A failed start releases the row for the next poll.
	if err := db.Release(ctx, item.ID); err != nil {
		t.Fatal(err)
	}
	if retry, err := db.Claim(ctx); err != nil || len(retry) != 1 {
		t.Fatal("released row was not reclaimed", err, retry)
	}
	// A crashed worker's lease expires.
	if _, err := db.db.ExecContext(ctx, `UPDATE kyc.outbox SET claimed_at=now() - interval '2 minutes'`); err != nil {
		t.Fatal(err)
	}
	if expired, err := db.Claim(ctx); err != nil || len(expired) != 1 {
		t.Fatal("expired lease was not reclaimed", err, expired)
	}
	if err := db.MarkStarted(ctx, item.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.ExecContext(ctx, `UPDATE kyc.outbox SET claimed_at=now() - interval '2 minutes'`); err != nil {
		t.Fatal(err)
	}
	if done, err := db.Claim(ctx); err != nil || len(done) != 0 {
		t.Fatal("started row was claimed again", err, done)
	}
}
