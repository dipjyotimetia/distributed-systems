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
	"github.com/golang-jwt/jwt/v5"
	sdk "go.temporal.io/sdk/client"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

var decideSecret = []byte("synthetic-test-signing-key-for-kyc-decide")

// signalRecorder is the only Temporal call Decide makes.
type signalRecorder struct {
	sdk.Client
	signals []string
}

func (s *signalRecorder) SignalWorkflow(_ context.Context, workflowID, _, name string, _ any) error {
	s.signals = append(s.signals, workflowID+":"+name)
	return nil
}

func asUser(t *testing.T, user string) context.Context {
	t.Helper()
	raw, err := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": user, "exp": time.Now().Add(time.Hour).Unix()}).SignedString(decideSecret)
	if err != nil {
		t.Fatal(err)
	}
	return metadata.NewIncomingContext(context.Background(), metadata.Pairs("authorization", "Bearer "+raw, "x-request-id", "req-rpc"))
}

func TestDecideSignalsOnlyAfterFinalApproval(t *testing.T) {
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

	// A fresh customer per run: Apply returns the latest open or approved case.
	customer := 1_000_000 + time.Now().UnixNano()%1_000_000_000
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
	item, err := server.Apply(applicant, &kycv1.ApplyRequest{FullName: "Rpc Applicant", DocumentReference: "PEP-REVIEW"})
	if err != nil {
		t.Fatal(err)
	}

	proposed, err := server.Decide(asUser(t, "8"), &kycv1.DecideRequest{CaseId: item.Id, Approve: true})
	if err != nil || proposed.Status != store.StatusPendingApproval || len(temporal.signals) != 0 {
		t.Fatalf("%v %v signals=%v", proposed, err, temporal.signals)
	}
	if !proposed.PendingApproval || proposed.ProposedBy != 8 || proposed.ProposedDecision != "APPROVE" || proposed.ProposedAt == "" {
		t.Fatalf("decide response lacks the proposal: %v", proposed)
	}
	// The applicant keeps seeing an ordinary pending review, without proposal details.
	if got, err := server.GetStatus(applicant, &kycv1.GetStatusRequest{}); err != nil || got.Status != "PENDING" || got.Latest.Status != "PENDING" ||
		got.Latest.PendingApproval || got.Latest.ProposedBy != 0 || got.Latest.ProposedAt != "" || got.Latest.SubmittedAt == "" {
		t.Fatalf("%v %v", got, err)
	}
	queue, err := server.Queue(asUser(t, "9"), &kycv1.QueueRequest{})
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, queued := range queue.Cases {
		if queued.Id == item.Id {
			found = true
			if !queued.PendingApproval || queued.ProposedBy != 8 || queued.ProposedDecision != "APPROVE" || queued.ProposedAt == "" || queued.Status != store.StatusPendingApproval {
				t.Fatalf("queue entry lacks the proposal: %v", queued)
			}
		}
	}
	if !found {
		t.Fatal("proposal missing from the queue")
	}
	if _, err := server.Decide(asUser(t, "8"), &kycv1.DecideRequest{CaseId: item.Id, Approve: true}); status.Code(err) != codes.PermissionDenied || len(temporal.signals) != 0 {
		t.Fatalf("same operator: %v signals=%v", err, temporal.signals)
	}
	if _, err := server.Decide(asUser(t, "77"), &kycv1.DecideRequest{CaseId: item.Id, Approve: true}); status.Code(err) != codes.PermissionDenied {
		t.Fatalf("non-operator: %v", err)
	}
	final, err := server.Decide(asUser(t, "9"), &kycv1.DecideRequest{CaseId: item.Id, Approve: true})
	if err != nil || final.Status != "APPROVED" || len(temporal.signals) != 1 || temporal.signals[0] != item.Id+":kycDecisionV1" {
		t.Fatalf("%v %v signals=%v", final, err, temporal.signals)
	}
	if _, err := server.Decide(asUser(t, "9"), &kycv1.DecideRequest{CaseId: item.Id, Approve: true}); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("decided case: %v", err)
	}
}
