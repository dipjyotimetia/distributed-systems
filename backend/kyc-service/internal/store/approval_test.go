package store

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
)

func operator(id int64) audit.Actor { return audit.Operator(id, "req-test", "") }

// testStore opens the DB-gated test database with a clean case set. audit_events
// is append-only, so it is never cleaned: tests look events up by subject and
// verify the whole accumulated chain.
func testStore(t *testing.T) *Store {
	t.Helper()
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
	return db
}

// actions lists audit actions oldest first (List returns newest first).
func actions(events []audit.Event) string {
	var names []string
	for i := len(events) - 1; i >= 0; i-- {
		names = append(names, events[i].Action)
	}
	return strings.Join(names, ",")
}

func assertChainIntact(t *testing.T, db *Store) {
	t.Helper()
	report, err := db.VerifyAudit(context.Background())
	if err != nil || !report.OK || report.Checked == 0 {
		t.Fatalf("audit chain: %+v %v", report, err)
	}
}

func TestFourEyesApprovalNeedsSecondOperator(t *testing.T) {
	db := testStore(t)
	ctx := context.Background()
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	item, err := db.Apply(ctx, 51, "Hedy", "PEP-REVIEW")
	if err != nil {
		t.Fatal(err)
	}
	// First operator's approval is only a proposal: no decision row, not final.
	proposed, err := db.RecordDecision(ctx, item.ID, true, operator(8))
	if err != nil || proposed.Final || proposed.Case.Status != StatusPendingApproval {
		t.Fatalf("%+v %v", proposed, err)
	}
	if decision, err := db.Decision(ctx, item.ID); err != nil || decision != nil {
		t.Fatalf("a proposal must not be a decision: %v %v", decision, err)
	}
	if queue, err := db.Queue(ctx); err != nil || len(queue) != 1 || queue[0].Status != StatusPendingApproval {
		t.Fatalf("pending approval missing from the queue: %v %v", queue, err)
	}
	// Applying again must not open a second case while one waits for approval.
	if again, err := db.Apply(ctx, 51, "Hedy", "PEP-REVIEW"); err != nil || again.ID != item.ID {
		t.Fatalf("duplicate case: %v %v", again, err)
	}
	// The proposer cannot approve or reject their own proposal.
	for _, approve := range []bool{true, false} {
		if _, err := db.RecordDecision(ctx, item.ID, approve, operator(8)); !errors.Is(err, approval.ErrSameOperator) {
			t.Fatalf("same operator (approve=%v): %v", approve, err)
		}
	}
	// A second operator approves: now final.
	final, err := db.RecordDecision(ctx, item.ID, true, operator(9))
	if err != nil || !final.Final || final.Case.Status != "APPROVED" {
		t.Fatalf("%+v %v", final, err)
	}
	if decision, err := db.Decision(ctx, item.ID); err != nil || decision == nil || !*decision {
		t.Fatalf("final decision not stored: %v %v", decision, err)
	}
	if _, err := db.RecordDecision(ctx, item.ID, true, operator(9)); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("decided case accepted another decision: %v", err)
	}
	events, err := db.Audit(ctx, "kyc_case", item.ID, 50)
	if err != nil {
		t.Fatal(err)
	}
	want := "kyc.decision.proposed,kyc.decision.self_approval_refused,kyc.decision.self_approval_refused,kyc.decision.approved"
	if got := actions(events); got != want {
		t.Fatalf("audit trail %s, want %s", got, want)
	}
	if events[0].ActorID != 9 || events[0].RequestID != "req-test" || events[0].ActorRoles[0] != "operator" {
		t.Fatalf("approval event %+v", events[0])
	}
	assertChainIntact(t, db)
}

func TestFourEyesRejectionAndStandardRisk(t *testing.T) {
	db := testStore(t)
	ctx := context.Background()
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	high, _ := db.Apply(ctx, 52, "Ida", "PEP-REVIEW")
	if _, err := db.RecordDecision(ctx, high.ID, true, operator(8)); err != nil {
		t.Fatal(err)
	}
	// The second operator rejects the proposal: the case returns to the first queue state.
	back, err := db.RecordDecision(ctx, high.ID, false, operator(9))
	if err != nil || back.Final || back.Case.Status != "PENDING" {
		t.Fatalf("%+v %v", back, err)
	}
	// Rejecting a high-risk case outright never needs a second operator.
	reject, err := db.RecordDecision(ctx, high.ID, false, operator(8))
	if err != nil || !reject.Final || reject.Case.Status != "REJECTED" {
		t.Fatalf("%+v %v", reject, err)
	}
	// A reference outside the rule is decided by a single operator.
	plain, _ := db.Apply(ctx, 53, "Jan", "REVIEW")
	one, err := db.RecordDecision(ctx, plain.ID, true, operator(8))
	if err != nil || !one.Final || one.Case.Status != "APPROVED" {
		t.Fatalf("%+v %v", one, err)
	}
	events, err := db.Audit(ctx, "kyc_case", high.ID, 50)
	if err != nil {
		t.Fatal(err)
	}
	if got := actions(events); got != "kyc.decision.proposed,kyc.decision.proposal_rejected,kyc.decision.recorded" {
		t.Fatalf("audit trail %s", got)
	}
	assertChainIntact(t, db)
}

func TestAuditEventsAreAppendOnlyAndTamperEvident(t *testing.T) {
	db := testStore(t)
	ctx := context.Background()
	item, _ := db.Apply(ctx, 54, "Kay", "REVIEW")
	if _, err := db.RecordDecision(ctx, item.ID, true, operator(8)); err != nil {
		t.Fatal(err)
	}
	for _, statement := range []string{
		`UPDATE kyc.audit_events SET actor_id=1`,
		`DELETE FROM kyc.audit_events`,
		`TRUNCATE kyc.audit_events`,
	} {
		if _, err := db.db.ExecContext(ctx, statement); err == nil || !strings.Contains(err.Error(), "append-only") {
			t.Fatalf("%s was not rejected by the trigger: %v", statement, err)
		}
	}
	assertChainIntact(t, db)
	// A privileged actor who disables the trigger and edits a row is still caught
	// by the verifier. The edit runs in a transaction that is rolled back, so the
	// shared chain is left intact.
	tx, err := db.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `ALTER TABLE kyc.audit_events DISABLE TRIGGER audit_events_no_update_delete`); err != nil {
		t.Skip("test role cannot disable triggers: ", err)
	}
	if _, err := tx.ExecContext(ctx, `UPDATE kyc.audit_events SET after_state='{"status":"REJECTED"}' WHERE subject_id=$1`, item.ID); err != nil {
		t.Fatal(err)
	}
	report, err := db.audit.Verify(ctx, tx)
	if err != nil || report.OK || report.FirstBrokenSeq == 0 || !strings.Contains(report.Reason, "modified") {
		t.Fatalf("tampering not detected: %+v %v", report, err)
	}
}

func TestConcurrentDecisionsKeepChainLinear(t *testing.T) {
	db := testStore(t)
	ctx := context.Background()
	const cases = 12
	ids := make([]string, cases)
	for i := range ids {
		item, err := db.Apply(ctx, int64(100+i), "Concurrent", "REVIEW")
		if err != nil {
			t.Fatal(err)
		}
		ids[i] = item.ID
	}
	errs := make(chan error, cases)
	for _, id := range ids {
		go func() {
			_, err := db.RecordDecision(ctx, id, true, operator(8))
			errs <- err
		}()
	}
	for range ids {
		if err := <-errs; err != nil {
			t.Fatal(err)
		}
	}
	assertChainIntact(t, db)
}
