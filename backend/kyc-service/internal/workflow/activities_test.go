package workflow

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/store"
	"go.temporal.io/sdk/temporal"
)

func TestHighRiskReferencesAreNeverAutoApproved(t *testing.T) {
	url := os.Getenv("KYC_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("KYC_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	cases, err := store.Open(url, []byte("synthetic-audit-hmac-key-0123456789"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { cases.Close() })
	if err := cases.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	cases.FourEyes = approval.ParseRule("PEP-REVIEW,REJECT")
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", url)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		for _, statement := range []string{
			`DELETE FROM kyc.outbox WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id IN (201,202,203))`,
			`DELETE FROM kyc.cases WHERE customer_id IN (201,202,203)`,
		} {
			if _, err := cleanup.ExecContext(ctx, statement); err != nil {
				t.Error(err)
			}
		}
	})
	activities := &Activities{Store: cases}
	for _, tc := range []struct {
		customer  int64
		reference string
		want      string
	}{
		{201, "PEP-REVIEW", "REVIEW"}, // would be approved by the fixture screener
		{202, "REJECT", "REJECT"},     // the screener already rejects it
		{203, "passport", "passport"}, // not high risk
	} {
		item, err := cases.Apply(ctx, tc.customer, "Workflow", tc.reference)
		if err != nil {
			t.Fatal(err)
		}
		if got, err := activities.LoadReference(ctx, item.ID); err != nil || got != tc.want {
			t.Fatalf("%s: LoadReference = %q, %v; want %q", tc.reference, got, err, tc.want)
		}
		if tc.reference == "PEP-REVIEW" {
			err := activities.Complete(ctx, item.ID, "APPROVED")
			var application *temporal.ApplicationError
			if !errors.As(err, &application) || !application.NonRetryable() {
				t.Fatalf("automated approval of a high-risk case: %v", err)
			}
		}
	}
}
