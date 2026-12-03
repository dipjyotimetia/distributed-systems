package rpc

import (
	"context"
	"database/sql"
	"os"
	"strconv"
	"testing"
	"time"

	kycv1 "github.com/dipjyotimetia/distributed-systems/backend/kyc-service/gen/kyc/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/store"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

func TestDecideActionsRefuseStaleState(t *testing.T) {
	url := os.Getenv("KYC_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("KYC_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := store.Open(url, []byte("synthetic-audit-hmac-key-0123456789"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	db.FourEyes = approval.ParseRule("PEP-REVIEW")
	temporal := &signalRecorder{}
	server := &Server{Store: db, Secret: decideSecret, Operators: map[int64]bool{8: true, 9: true}, Temporal: temporal}

	customer := 2_000_000 + time.Now().UnixNano()%1_000_000_000
	applicant := asUser(t, strconv.FormatInt(customer, 10))
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", url)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		for _, statement := range []string{
			`DELETE FROM kyc.pending_approvals WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id=$1)`,
			`DELETE FROM kyc.decisions WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id=$1)`,
			`DELETE FROM kyc.outbox WHERE case_id IN (SELECT id FROM kyc.cases WHERE customer_id=$1)`,
			`DELETE FROM kyc.cases WHERE customer_id=$1`,
		} {
			if _, err := cleanup.ExecContext(ctx, statement, customer); err != nil {
				t.Error(err)
			}
		}
	})
	item, err := server.Apply(applicant, &kycv1.ApplyRequest{FullName: "Stale Rpc", DocumentReference: "PEP-REVIEW"})
	if err != nil {
		t.Fatal(err)
	}
	decide := func(operator string, action kycv1.DecideAction, expected int64) (*kycv1.Case, error) {
		return server.Decide(asUser(t, operator), &kycv1.DecideRequest{CaseId: item.Id, Action: action, ExpectedProposedBy: expected})
	}

	if proposed, err := decide("8", kycv1.DecideAction_DECIDE_ACTION_APPROVE, 0); err != nil || !proposed.PendingApproval {
		t.Fatalf("%v %v", proposed, err)
	}
	if back, err := decide("8", kycv1.DecideAction_DECIDE_ACTION_WITHDRAW_PROPOSAL, 8); err != nil || back.Status != "PENDING" {
		t.Fatalf("%v %v", back, err)
	}
	// A stale Withdraw and a stale Reject proposal must not reject the applicant.
	if _, err := decide("8", kycv1.DecideAction_DECIDE_ACTION_WITHDRAW_PROPOSAL, 8); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("stale withdraw: %v", err)
	}
	if _, err := decide("9", kycv1.DecideAction_DECIDE_ACTION_REJECT_PROPOSAL, 8); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("stale reject proposal: %v", err)
	}
	if got, err := server.GetStatus(applicant, &kycv1.GetStatusRequest{}); err != nil || got.Status != "PENDING" || len(temporal.signals) != 0 {
		t.Fatalf("applicant %v %v signals=%v", got, err, temporal.signals)
	}
	if _, err := decide("9", kycv1.DecideAction(99), 0); status.Code(err) != codes.InvalidArgument {
		t.Fatalf("unknown action: %v", err)
	}
	// 9 proposes; 8's old Withdraw (expected proposer 8) fails, 9's approve of own proposal is denied.
	if _, err := decide("9", kycv1.DecideAction_DECIDE_ACTION_APPROVE, 0); err != nil {
		t.Fatal(err)
	}
	if _, err := decide("8", kycv1.DecideAction_DECIDE_ACTION_WITHDRAW_PROPOSAL, 8); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("withdraw of someone else's proposal: %v", err)
	}
	if _, err := decide("9", kycv1.DecideAction_DECIDE_ACTION_APPROVE_PROPOSAL, 9); status.Code(err) != codes.PermissionDenied {
		t.Fatalf("self approval: %v", err)
	}
	if final, err := decide("8", kycv1.DecideAction_DECIDE_ACTION_APPROVE_PROPOSAL, 9); err != nil || final.Status != "APPROVED" || len(temporal.signals) != 1 {
		t.Fatalf("%v %v signals=%v", final, err, temporal.signals)
	}
}
