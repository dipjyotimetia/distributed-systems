package store

import (
	"context"
	"slices"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/screen"

	"go.opentelemetry.io/otel/trace"
)

func TestApplyAndDecision(t *testing.T) {
	db := testStore(t, 42)
	ctx := context.Background()
	first, err := db.Apply(ctx, 42, "Ada", "REVIEW")
	if err != nil || first.Status != "PENDING" || first.SubmittedAt.IsZero() || time.Since(first.SubmittedAt) > time.Minute {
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

// The outbox is shared by every test and package that applies for KYC, so these
// assertions look only at this test's own row.
func TestClaimLeasesUntilStarted(t *testing.T) {
	db := testStore(t, 7)
	ctx := context.Background()
	item, err := db.Apply(ctx, 7, "Grace", "REVIEW")
	if err != nil {
		t.Fatal(err)
	}
	claims := func() bool {
		claimed, err := db.Claim(ctx)
		if err != nil {
			t.Fatal(err)
		}
		return slices.ContainsFunc(claimed, func(c Claimed) bool { return c.ID == item.ID })
	}
	if !claims() {
		t.Fatal("fresh row was not claimed")
	}
	if claims() {
		t.Fatal("leased row was claimed twice")
	}
	// A failed start releases the row for the next poll.
	if err := db.Release(ctx, item.ID); err != nil {
		t.Fatal(err)
	}
	if !claims() {
		t.Fatal("released row was not reclaimed")
	}
	// A crashed worker's lease expires.
	if _, err := db.db.ExecContext(ctx, `UPDATE kyc.outbox SET claimed_at=now() - interval '2 minutes' WHERE case_id=$1`, item.ID); err != nil {
		t.Fatal(err)
	}
	if !claims() {
		t.Fatal("expired lease was not reclaimed")
	}
	if err := db.MarkStarted(ctx, item.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.ExecContext(ctx, `UPDATE kyc.outbox SET claimed_at=now() - interval '2 minutes' WHERE case_id=$1`, item.ID); err != nil {
		t.Fatal(err)
	}
	if claims() {
		t.Fatal("started row was claimed again")
	}
}

// The traceparent of the applying request is kept with the outbox row, so the worker
// can start the review workflow inside the same trace.
func TestOutboxKeepsTraceParent(t *testing.T) {
	db := testStore(t, 8)
	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID:    trace.TraceID{0xa, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15},
		SpanID:     trace.SpanID{0xb, 1, 2, 3, 4, 5, 6, 7},
		TraceFlags: trace.FlagsSampled,
	})
	ctx := trace.ContextWithSpanContext(context.Background(), sc)
	item, err := db.Apply(ctx, 8, "Ada", "TRACE")
	if err != nil {
		t.Fatal(err)
	}
	claimed, err := db.Claim(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	want := "00-" + sc.TraceID().String() + "-" + sc.SpanID().String() + "-01"
	for _, c := range claimed {
		if c.ID == item.ID {
			if c.TraceParent != want {
				t.Fatalf("trace parent = %q, want %q", c.TraceParent, want)
			}
			return
		}
	}
	t.Fatal("row was not claimed")
}

// The queue must list every pending case the screener sends to an operator, or
// those cases wait forever. It lists exactly what screen.Assess routes to REVIEW
// plus high-risk (four-eyes) references.
func TestQueueListsWhatTheScreenerSendsToReview(t *testing.T) {
	db := testStore(t, 66, 67, 68, 69, 70)
	db.FourEyes = approval.ParseRule("AU7654321")
	ctx := context.Background()
	for _, tc := range []struct {
		customer  int64
		reference string
		queued    bool
	}{
		{66, "passport", true},
		{67, "REVIEW", true},
		{68, "AU1234567", false},
		{69, "REJECT", false},
		{70, "AU7654321", true}, // structured, but high risk
	} {
		item, err := db.Apply(ctx, tc.customer, "Queue", tc.reference)
		if err != nil {
			t.Fatal(err)
		}
		routed := screen.Assess(tc.reference) == "REVIEW" || db.FourEyes.HighRisk(tc.reference)
		if routed != tc.queued {
			t.Fatalf("%q: screener routes to review = %v, test expects %v", tc.reference, routed, tc.queued)
		}
		if got := queued(t, db, item.ID, "PENDING"); got != tc.queued {
			t.Fatalf("%q: queued = %v, want %v", tc.reference, got, tc.queued)
		}
	}
}
