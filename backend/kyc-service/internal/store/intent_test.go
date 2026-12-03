package store

import (
	"context"
	"errors"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
)

// assertUntouched checks that a refused intent changed nothing: same status, no
// decision row, and the audit trail is exactly what it was.
func assertUntouched(t *testing.T, db *Store, id, status, trail string) {
	t.Helper()
	ctx := context.Background()
	var got string
	if err := db.db.QueryRowContext(ctx, `SELECT status FROM kyc.cases WHERE id=$1`, id).Scan(&got); err != nil || got != status {
		t.Fatalf("status %q (%v), want %q", got, err, status)
	}
	if decision, err := db.Decision(ctx, id); err != nil || decision != nil {
		t.Fatalf("a refused intent stored a decision: %v %v", decision, err)
	}
	events, err := db.Audit(ctx, "kyc_case", id, 20)
	if err != nil || actions(events) != trail {
		t.Fatalf("audit trail %q (%v), want %q", actions(events), err, trail)
	}
}

func TestStaleIntentsAreRefusedWithoutWriting(t *testing.T) {
	db := testStore(t, 61, 62, 63)
	ctx := context.Background()
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	const trail = "kyc.decision.proposed,kyc.decision.proposal_withdrawn"

	t.Run("second withdraw after a withdraw", func(t *testing.T) {
		item, _ := db.Apply(ctx, 61, "Stale One", "PEP-REVIEW")
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Approve: true}, operator(8)); err != nil {
			t.Fatal(err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindWithdraw}, operator(8)); err != nil {
			t.Fatal(err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindWithdraw}, operator(8)); !errors.Is(err, ErrStale) {
			t.Fatalf("stale withdraw: %v", err)
		}
		assertUntouched(t, db, item.ID, "PENDING", trail)
		// The legacy flag has no such guard: this is the bug the explicit action prevents.
	})

	t.Run("reject proposal after a withdraw", func(t *testing.T) {
		item, _ := db.Apply(ctx, 62, "Stale Two", "PEP-REVIEW")
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Approve: true}, operator(8)); err != nil {
			t.Fatal(err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindWithdraw}, operator(8)); err != nil {
			t.Fatal(err)
		}
		for _, kind := range []Kind{KindRejectProposal, KindApproveProposal} {
			if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: kind, ExpectedProposer: 8}, operator(9)); !errors.Is(err, ErrStale) {
				t.Fatalf("kind %d on a withdrawn proposal: %v", kind, err)
			}
		}
		assertUntouched(t, db, item.ID, "PENDING", trail)
	})

	t.Run("stale withdraw against a newer proposal by someone else", func(t *testing.T) {
		item, _ := db.Apply(ctx, 63, "Stale Three", "PEP-REVIEW")
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Approve: true}, operator(8)); err != nil {
			t.Fatal(err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindWithdraw}, operator(8)); err != nil {
			t.Fatal(err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Approve: true}, operator(9)); err != nil {
			t.Fatal(err)
		}
		const newer = trail + ",kyc.decision.proposed"
		// Operator 8's stale Withdraw must not touch operator 9's proposal.
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindWithdraw, ExpectedProposer: 8}, operator(8)); !errors.Is(err, ErrStale) {
			t.Fatalf("stale withdraw: %v", err)
		}
		// A decision made against the old proposer is refused too.
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindApproveProposal, ExpectedProposer: 8}, operator(10)); !errors.Is(err, ErrStale) {
			t.Fatalf("approve against the wrong proposer: %v", err)
		}
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindRejectProposal, ExpectedProposer: 8}, operator(10)); !errors.Is(err, ErrStale) {
			t.Fatalf("reject against the wrong proposer: %v", err)
		}
		assertUntouched(t, db, item.ID, StatusPendingApproval, newer)
		// With the right proposer the second operator can still approve.
		final, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindApproveProposal, ExpectedProposer: 9}, operator(10))
		if err != nil || !final.Final || final.Case.Status != "APPROVED" {
			t.Fatalf("%+v %v", final, err)
		}
	})

	t.Run("actions that do not fit the state", func(t *testing.T) {
		item, _ := db.Apply(ctx, 61, "Stale One", "PEP-REVIEW")
		for _, kind := range []Kind{KindWithdraw, KindApproveProposal, KindRejectProposal} {
			if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: kind}, operator(8)); !errors.Is(err, ErrStale) {
				t.Fatalf("kind %d on a PENDING case: %v", kind, err)
			}
		}
		assertUntouched(t, db, item.ID, "PENDING", trail)
		if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindApprove}, operator(8)); err != nil {
			t.Fatal(err)
		}
		for _, kind := range []Kind{KindApprove, KindReject} {
			if _, err := db.RecordIntent(ctx, item.ID, Intent{Kind: kind}, operator(9)); !errors.Is(err, ErrStale) {
				t.Fatalf("kind %d on a proposal: %v", kind, err)
			}
		}
		assertUntouched(t, db, item.ID, StatusPendingApproval, trail+",kyc.decision.proposed")
	})
}

func TestExplicitRejectFinalizesAPendingCase(t *testing.T) {
	db := testStore(t, 64)
	ctx := context.Background()
	item, _ := db.Apply(ctx, 64, "Plain", "REVIEW")
	result, err := db.RecordIntent(ctx, item.ID, Intent{Kind: KindReject}, operator(8))
	if err != nil || !result.Final || result.Case.Status != "REJECTED" {
		t.Fatalf("%+v %v", result, err)
	}
}

func TestOrphanPendingApprovalRowIsNotAProposal(t *testing.T) {
	db := testStore(t, 65)
	ctx := context.Background()
	item, _ := db.Apply(ctx, 65, "Orphan", "REVIEW")
	if _, err := db.db.ExecContext(ctx, `INSERT INTO kyc.pending_approvals (case_id, proposed_by) VALUES ($1, 8)`, item.ID); err != nil {
		t.Fatal(err)
	}
	queue, err := db.Queue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	for _, queued := range queue {
		if queued.ID == item.ID && (queued.PendingApproval || queued.ProposedBy != 0) {
			t.Fatalf("an orphan row produced a proposal: %+v", queued)
		}
	}
}
