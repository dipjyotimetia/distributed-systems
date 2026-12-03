package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
)

func operator(id int64) audit.Actor { return audit.Operator(id, "req-test", "") }

var testAuditKey = []byte("synthetic-audit-hmac-key-0123456789")

// testStore opens the DB-gated test database. Packages run in parallel against
// one database, so a test only removes (before and after) the cases of the
// customer ids it owns. audit_events is append-only and never cleaned: tests
// look events up by subject and verify the whole accumulated chain.
func testStore(t *testing.T, customers ...int64) *Store {
	t.Helper()
	url := os.Getenv("KYC_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("KYC_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := Open(url, testAuditKey)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	clean := func() {
		for _, statement := range []string{
			`DELETE FROM kyc.pending_approvals WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id = ANY($1))`,
			`DELETE FROM kyc.decisions WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id = ANY($1))`,
			`DELETE FROM kyc.outbox WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id = ANY($1))`,
			`DELETE FROM kyc.cases WHERE customer_id = ANY($1)`,
		} {
			if _, err := db.db.ExecContext(ctx, statement, customers); err != nil {
				t.Error(err)
			}
		}
	}
	clean()
	// Registered after db.Close, so it runs first.
	t.Cleanup(clean)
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
	db := testStore(t, 51)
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
	if !queued(t, db, item.ID, StatusPendingApproval) {
		t.Fatal("pending approval missing from the queue")
	}
	if !proposed.Case.PendingApproval || proposed.Case.ProposedBy != 8 {
		t.Fatalf("decision result lacks the proposal: %+v", proposed.Case)
	}
	queue, err := db.Queue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	for _, queuedCase := range queue {
		if queuedCase.ID != item.ID {
			continue
		}
		if !queuedCase.PendingApproval || queuedCase.ProposedBy != 8 || time.Since(queuedCase.ProposedAt) > time.Minute || queuedCase.ProposedAt.IsZero() {
			t.Fatalf("queue lacks the proposal details: %+v", queuedCase)
		}
	}
	// Applying again must not open a second case while one waits for approval.
	if again, err := db.Apply(ctx, 51, "Hedy", "PEP-REVIEW"); err != nil || again.ID != item.ID {
		t.Fatalf("duplicate case: %v %v", again, err)
	}
	// The proposer cannot approve their own proposal.
	if _, err := db.RecordDecision(ctx, item.ID, true, operator(8)); !errors.Is(err, approval.ErrSameOperator) {
		t.Fatalf("same operator: %v", err)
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
	want := "kyc.decision.proposed,kyc.decision.self_approval_refused,kyc.decision.approved"
	if got := actions(events); got != want {
		t.Fatalf("audit trail %s, want %s", got, want)
	}
	if events[0].ActorID != 9 || events[0].RequestID != "req-test" || events[0].ActorRoles[0] != "operator" {
		t.Fatalf("approval event %+v", events[0])
	}
	assertChainIntact(t, db)
}

func TestFourEyesRejectionAndStandardRisk(t *testing.T) {
	db := testStore(t, 52, 53)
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
	db := testStore(t, 54)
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

func queued(t *testing.T, db *Store, id, status string) bool {
	t.Helper()
	queue, err := db.Queue(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range queue {
		if item.ID == id && item.Status == status {
			return true
		}
	}
	return false
}

func TestConcurrentDecisionsKeepChainLinearAndVerifiable(t *testing.T) {
	const cases = 12
	customers := make([]int64, cases)
	for i := range customers {
		customers[i] = int64(100 + i)
	}
	db := testStore(t, customers...)
	ctx := context.Background()
	ids := make([]string, cases)
	for i, customer := range customers {
		item, err := db.Apply(ctx, customer, "Concurrent", "REVIEW")
		if err != nil {
			t.Fatal(err)
		}
		ids[i] = item.ID
	}
	// Verification runs in its own snapshot, so appends that commit while it
	// scans must never look like tampering.
	stop := make(chan struct{})
	verified := make(chan error, 1)
	go func() {
		for {
			select {
			case <-stop:
				verified <- nil
				return
			default:
			}
			if report, err := db.VerifyAudit(ctx); err != nil || !report.OK {
				verified <- fmt.Errorf("verification during appends: %+v %v", report, err)
				return
			}
		}
	}()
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
	close(stop)
	if err := <-verified; err != nil {
		t.Fatal(err)
	}
	assertChainIntact(t, db)
}

func TestProposerCanWithdrawTheirProposal(t *testing.T) {
	db := testStore(t, 55)
	ctx := context.Background()
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	item, _ := db.Apply(ctx, 55, "Lou", "PEP-REVIEW")
	if _, err := db.RecordDecision(ctx, item.ID, true, operator(8)); err != nil {
		t.Fatal(err)
	}
	back, err := db.RecordDecision(ctx, item.ID, false, operator(8))
	if err != nil || back.Final || back.Case.Status != "PENDING" {
		t.Fatalf("%+v %v", back, err)
	}
	events, _ := db.Audit(ctx, "kyc_case", item.ID, 10)
	if got := actions(events); got != "kyc.decision.proposed,kyc.decision.proposal_withdrawn" {
		t.Fatalf("audit trail %s", got)
	}
	// A high-risk reference is routed to the operator queue even though it is not "REVIEW".
	if !queued(t, db, item.ID, "PENDING") {
		t.Fatal("high-risk case is not in the operator queue")
	}
}

func TestAutomationNeverApprovesHighRiskCases(t *testing.T) {
	db := testStore(t, 56, 57, 58)
	ctx := context.Background()
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	high, _ := db.Apply(ctx, 56, "Mae", "PEP-REVIEW")
	if err := db.Complete(ctx, high.ID, "APPROVED"); !errors.Is(err, ErrApprovalRequired) {
		t.Fatalf("automated approval of a high-risk case: %v", err)
	}
	if current, _ := db.Latest(ctx, 56); current.Status != "PENDING" {
		t.Fatalf("status %s", current.Status)
	}
	// Automation may still reject, and ordinary references complete as before; both are audited.
	if err := db.Complete(ctx, high.ID, "REJECTED"); err != nil {
		t.Fatal(err)
	}
	plain, _ := db.Apply(ctx, 57, "Ned", "passport")
	if err := db.Complete(ctx, plain.ID, "APPROVED"); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{high.ID, plain.ID} {
		events, _ := db.Audit(ctx, "kyc_case", id, 10)
		if len(events) != 1 || events[0].Action != "kyc.screening.completed" || events[0].ActorID != 0 || events[0].ActorRoles[0] != "system" {
			t.Fatalf("automated completion not audited as the system: %+v", events)
		}
	}
	// Completing again is a no-op and adds no event.
	if err := db.Complete(ctx, plain.ID, "APPROVED"); err != nil {
		t.Fatal(err)
	}
	if events, _ := db.Audit(ctx, "kyc_case", plain.ID, 10); len(events) != 1 {
		t.Fatalf("repeat completion changed the audit trail: %d events", len(events))
	}
	// After a four-eyes approval the stored decision lets the workflow's Complete through.
	reviewed, _ := db.Apply(ctx, 58, "Oz", "PEP-REVIEW")
	if _, err := db.RecordDecision(ctx, reviewed.ID, true, operator(8)); err != nil {
		t.Fatal(err)
	}
	if _, err := db.RecordDecision(ctx, reviewed.ID, true, operator(9)); err != nil {
		t.Fatal(err)
	}
	if err := db.Complete(ctx, reviewed.ID, "APPROVED"); err != nil {
		t.Fatal(err)
	}
	if err := db.Complete(ctx, "00000000-0000-0000-0000-000000000000", "APPROVED"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("unknown case: %v", err)
	}
	assertChainIntact(t, db)
}

func TestOpenRequiresAnAuditKey(t *testing.T) {
	if _, err := Open("postgres://unused", []byte("short")); err == nil {
		t.Fatal("store opened without a usable audit key")
	}
}
