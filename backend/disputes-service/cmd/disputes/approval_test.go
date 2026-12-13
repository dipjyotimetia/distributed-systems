package main

import (
	"context"
	"database/sql"
	"fmt"
	"net/http"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	casesmodel "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/httpapi"
)

type auditPage struct {
	Items []audit.Event `json:"items"`
}

// trail returns the audit actions for a dispute, oldest first.
func trail(t *testing.T, routes http.Handler, operator string, id int64) string {
	t.Helper()
	page := parse[auditPage](t, call(routes, "GET", fmt.Sprintf("/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=%d", id), operator, ""))
	names := make([]string, 0, len(page.Items))
	for i := len(page.Items) - 1; i >= 0; i-- {
		names = append(names, strings.TrimPrefix(page.Items[i].Action, "dispute."))
	}
	return strings.Join(names, ",")
}

func TestFourEyesResolutionAndAuditTrail(t *testing.T) {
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
	base := time.Now().UnixNano()
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", dsn)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.workflow_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2",
		} {
			if _, err := cleanup.ExecContext(ctx, statement, base, base+50); err != nil {
				t.Error(err)
			}
		}
	})

	s := mustStore(t, db)
	policy, err := approval.ParseThreshold("50000")
	if err != nil {
		t.Fatal(err)
	}
	a := httpapi.New(db, s, testKey, map[int64]bool{8: true, 12: true}, lifecycleTransfers{}, 24*time.Hour).WithFourEyes(policy)
	routes := a.Routes()
	first, second, customer := signed(t, "8"), signed(t, "12"), signed(t, "7")
	const queue = "/api/v1/operations/disputes"
	newCase := func(i int64) casesmodel.Case {
		c, _, err := s.Create(ctx, 7, base+i, "Disputed charge", 24*time.Hour, nil, "")
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	path := func(c casesmodel.Case, suffix string) string { return fmt.Sprintf("%s/%d/%s", queue, c.ID, suffix) }
	signals := func(c casesmodel.Case) int {
		var n int
		if err := db.QueryRowContext(ctx, "SELECT count(*) FROM disputes.signal_outbox WHERE case_id=$1", c.ID).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}

	// The operator-declared amount cannot route around four-eyes: even a tiny
	// declared amount below the threshold needs a second operator (fail closed).
	small := newCase(1)
	expect(t, call(routes, "POST", path(small, "resolve"), first, `{"resolution":"Refund granted","amountMinor":1}`), 202)
	if signals(small) != 0 {
		t.Fatal("a low declared amount resolved the dispute with one operator")
	}
	expect(t, call(routes, "POST", path(small, "resolution/approve"), first, ""), 403)
	expect(t, call(routes, "POST", path(small, "resolution/approve"), second, ""), 200)
	if got := trail(t, routes, first, small.ID); got != "resolution.proposed,resolution.self_approval_refused,resolution.approved" {
		t.Fatalf("small dispute trail %s", got)
	}
	// The declared amount is informational and always recorded in the audit state.
	events := parse[auditPage](t, call(routes, "GET", fmt.Sprintf("/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=%d", small.ID), first, ""))
	if len(events.Items) == 0 || !strings.Contains(string(events.Items[0].After), `"amountMinor":1`) {
		t.Fatalf("approved audit state lacks the declared amount: %+v", events.Items)
	}
	expect(t, call(routes, "POST", path(small, "resolve"), first, `{"resolution":"x","amountMinor":-1}`), 400)

	// Above it, the first resolution is only a proposal: no resolution, no workflow signal.
	big := newCase(2)
	proposed := call(routes, "POST", path(big, "resolve"), first, `{"resolution":"Refund in full","amountMinor":90000}`)
	expect(t, proposed, 202)
	if c := parse[casesmodel.Case](t, proposed); c.Status != "OPEN" || c.Pending == nil || c.Pending.ProposedBy != 8 ||
		c.Pending.AmountMinor == nil || *c.Pending.AmountMinor != 90000 || c.Resolution != nil || c.InvestigationStage != "AWAITING_APPROVAL" {
		t.Fatalf("proposal %+v", c)
	}
	if signals(big) != 0 {
		t.Fatal("a proposal queued a workflow signal")
	}
	// Customers never see the pending state.
	if c := parse[casesmodel.Case](t, call(routes, "GET", fmt.Sprintf("/api/v1/disputes/%d", big.ID), customer, "")); c.Pending != nil || c.InvestigationStage != "OPERATOR_REVIEW" {
		t.Fatalf("customer view leaks the proposal: %+v", c)
	}
	// Operators see it in the queue.
	var queued *casesmodel.Case
	for page := 1; queued == nil && page < 10; page++ {
		result := parse[struct {
			Items   []casesmodel.Case `json:"items"`
			HasMore bool              `json:"hasMore"`
		}](t, call(routes, "GET", fmt.Sprintf("%s?page=%d", queue, page), first, ""))
		for i := range result.Items {
			if result.Items[i].ID == big.ID {
				queued = &result.Items[i]
			}
		}
		if !result.HasMore {
			break
		}
	}
	if queued == nil || queued.Pending == nil {
		t.Fatalf("pending resolution missing from the operator queue: %+v", queued)
	}
	// Retrying is idempotent; a different text or another operator's resolve conflicts.
	expect(t, call(routes, "POST", path(big, "resolve"), first, `{"resolution":"Refund in full","amountMinor":90000}`), 202)
	expect(t, call(routes, "POST", path(big, "resolve"), first, `{"resolution":"Other text","amountMinor":90000}`), 409)
	expect(t, call(routes, "POST", path(big, "resolve"), second, `{"resolution":"Refund in full","amountMinor":90000}`), 409)

	// The proposer cannot approve; customers cannot approve; a second operator can.
	expect(t, call(routes, "POST", path(big, "resolution/approve"), first, ""), 403)
	expect(t, call(routes, "POST", path(big, "resolution/approve"), customer, ""), 403)
	expect(t, call(routes, "POST", path(big, "resolution/approve"), "", ""), 401)
	if signals(big) != 0 {
		t.Fatal("a refused approval queued a workflow signal")
	}
	approved := call(routes, "POST", path(big, "resolution/approve"), second, "")
	expect(t, approved, 200)
	if c := parse[casesmodel.Case](t, approved); c.Status != "RESOLVED" || c.Pending != nil || c.Resolution == nil || *c.Resolution != "Refund in full" {
		t.Fatalf("approved case %+v", c)
	}
	if signals(big) != 1 {
		t.Fatal("the approval did not queue the workflow signal")
	}
	expect(t, call(routes, "POST", path(big, "resolution/approve"), second, ""), 409)
	expect(t, call(routes, "POST", path(big, "resolution/reject"), second, ""), 409)
	want := "resolution.proposed,resolution.self_approval_refused,resolution.approved"
	if got := trail(t, routes, second, big.ID); got != want {
		t.Fatalf("audit trail %s, want %s", got, want)
	}

	// With a threshold configured an undeclared amount fails closed. A different
	// operator can reject the proposal, which leaves the dispute open.
	unknown := newCase(3)
	expect(t, call(routes, "POST", path(unknown, "resolve"), first, `{"resolution":"Unknown amount"}`), 202)
	rejected := call(routes, "POST", path(unknown, "resolution/reject"), second, "")
	expect(t, rejected, 200)
	if c := parse[casesmodel.Case](t, rejected); c.Status != "OPEN" || c.Pending != nil || c.InvestigationStage != "OPERATOR_REVIEW" {
		t.Fatalf("rejected case %+v", c)
	}
	if signals(unknown) != 0 {
		t.Fatal("a rejected proposal queued a workflow signal")
	}
	expect(t, call(routes, "POST", path(unknown, "resolve"), first, `{"resolution":"Smaller refund","amountMinor":100}`), 202)
	if got := trail(t, routes, first, unknown.ID); got != "resolution.proposed,resolution.rejected,resolution.proposed" {
		t.Fatalf("audit trail %s", got)
	}

	// A proposer may withdraw their own proposal.
	withdrawn := newCase(4)
	expect(t, call(routes, "POST", path(withdrawn, "resolve"), first, `{"resolution":"Oops","amountMinor":70000}`), 202)
	expect(t, call(routes, "POST", path(withdrawn, "resolution/reject"), first, ""), 200)
	if got := trail(t, routes, first, withdrawn.ID); got != "resolution.proposed,resolution.withdrawn" {
		t.Fatalf("audit trail %s", got)
	}
	expect(t, call(routes, "POST", path(withdrawn, "resolution/reject"), first, ""), 409)
	// After withdrawing, the same operator still cannot resolve single-handedly.
	expect(t, call(routes, "POST", path(withdrawn, "resolve"), first, `{"resolution":"Oops","amountMinor":1}`), 202)
	if signals(withdrawn) != 0 {
		t.Fatal("a re-proposal after withdrawal resolved the dispute")
	}
	expect(t, call(routes, "POST", fmt.Sprintf("%s/%d/resolution/approve", queue, 1<<40), second, ""), 404)
	expect(t, call(routes, "POST", queue+"/bad/resolution/approve", second, ""), 400)

	// Evidence requests are operator mutations too, audited in the same transaction.
	evidence := newCase(5)
	expect(t, call(routes, "POST", path(evidence, "evidence-requests"), first, `{"text":"Send the receipt"}`), 200)
	if got := trail(t, routes, first, evidence.ID); got != "evidence.requested" {
		t.Fatalf("audit trail %s", got)
	}
	// An idempotent replay changes nothing, so it adds no audit event.
	expect(t, call(routes, "POST", path(evidence, "evidence-requests"), first, `{"text":"Send the receipt"}`), 200)
	if got := trail(t, routes, first, evidence.ID); got != "evidence.requested" {
		t.Fatalf("replay changed the audit trail: %s", got)
	}

	// Read and verify endpoints are protected by the operator allowlist.
	for _, request := range []string{"/api/v1/operations/disputes/audit/verify", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=1"} {
		expect(t, call(routes, "GET", request, "", ""), 401)
		expect(t, call(routes, "GET", request, customer, ""), 403)
	}
	for _, bad := range []string{
		"/api/v1/operations/disputes/audit/events?subjectType=dispute",
		"/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=1&limit=0",
		"/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=1&limit=abc",
	} {
		expect(t, call(routes, "GET", bad, first, ""), 400)
	}
	verified := call(routes, "GET", "/api/v1/operations/disputes/audit/verify", first, "")
	expect(t, verified, 200)
	if report := parse[audit.Report](t, verified); !report.OK || report.Checked == 0 {
		t.Fatalf("verify report %+v", report)
	}
}

func TestAuditTamperingAndConcurrency(t *testing.T) {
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
	base := time.Now().UnixNano()
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", dsn)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.workflow_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2",
		} {
			if _, err := cleanup.ExecContext(ctx, statement, base, base+50); err != nil {
				t.Error(err)
			}
		}
	})
	s := mustStore(t, db)

	// Concurrent resolutions serialise on the chain head, so the chain stays linear.
	const disputes = 10
	var wg sync.WaitGroup
	errs := make(chan error, disputes)
	for i := range int64(disputes) {
		c, _, err := s.Create(ctx, 7, base+i, "Concurrent", time.Hour, nil, "")
		if err != nil {
			t.Fatal(err)
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := s.Resolve(ctx, c.ID, audit.Operator(8, "req", ""), "Done", false, nil)
			errs <- err
		}()
	}
	// Verification during appends must see one consistent snapshot, never a
	// head that disagrees with the events it reads.
	stop := make(chan struct{})
	verified := make(chan error, 1)
	go func() {
		defer close(verified)
		for {
			select {
			case <-stop:
				return
			default:
			}
			if r, err := s.VerifyAudit(ctx); err != nil || !r.OK {
				verified <- fmt.Errorf("verify during appends: %+v %v", r, err)
				return
			}
		}
	}()
	wg.Wait()
	close(stop)
	if err := <-verified; err != nil {
		t.Fatal(err)
	}
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	report, err := s.VerifyAudit(ctx)
	if err != nil || !report.OK || report.Checked < disputes {
		t.Fatalf("chain after concurrent appends: %+v %v", report, err)
	}

	// Rows cannot be changed, deleted or truncated through normal SQL.
	for _, statement := range []string{
		"UPDATE disputes.audit_events SET actor_id=1",
		"DELETE FROM disputes.audit_events",
		"TRUNCATE disputes.audit_events",
	} {
		if _, err := db.ExecContext(ctx, statement); err == nil || !strings.Contains(err.Error(), "append-only") {
			t.Fatalf("%s was not rejected: %v", statement, err)
		}
	}

	// An actor who disables the trigger can edit a row, but the verifier names the
	// first broken link. The edit stays inside a transaction that is rolled back.
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "ALTER TABLE disputes.audit_events DISABLE TRIGGER audit_events_no_update_delete"); err != nil {
		t.Skip("test role cannot disable triggers: ", err)
	}
	var seq int64
	if err := tx.QueryRowContext(ctx, "SELECT max(seq) - 3 FROM disputes.audit_events").Scan(&seq); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(ctx, `UPDATE disputes.audit_events SET actor_id=999 WHERE seq=$1`, seq); err != nil {
		t.Fatal(err)
	}
	log, err := audit.New("disputes", testAuditKey)
	if err != nil {
		t.Fatal(err)
	}
	broken, err := log.Verify(ctx, tx)
	if err != nil || broken.OK || broken.FirstBrokenSeq != seq {
		t.Fatalf("tampering not detected at seq %d: %+v %v", seq, broken, err)
	}
}
