package rpc

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"strings"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/gen/kyc/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/store"
	sdk "go.temporal.io/sdk/client"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type Server struct {
	kycv1.UnimplementedKycServer
	Store     *store.Store
	Secret    []byte
	Operators map[int64]bool
	Temporal  sdk.Client
}

func (s *Server) Apply(ctx context.Context, request *kycv1.ApplyRequest) (*kycv1.Case, error) {
	customer, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	name := strings.TrimSpace(request.GetFullName())
	reference := strings.TrimSpace(request.GetDocumentReference())
	if name == "" || len(name) > 200 || reference == "" || len(reference) > 64 {
		return nil, status.Error(codes.InvalidArgument, "name and document reference are required")
	}
	item, err := s.Store.Apply(ctx, customer, name, reference)
	if err != nil {
		return nil, status.Error(codes.Internal, "could not store the application")
	}
	return customerView(item), nil
}

func (s *Server) GetStatus(ctx context.Context, _ *kycv1.GetStatusRequest) (*kycv1.Status, error) {
	customer, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	item, err := s.Store.Latest(ctx, customer)
	if err != nil {
		return nil, status.Error(codes.Internal, "could not read the application")
	}
	item = customerFacing(item)
	response := &kycv1.Status{Status: item.Status}
	if item.ID != "" {
		response.Latest = toProto(item)
	}
	return response, nil
}

func (s *Server) Queue(ctx context.Context, _ *kycv1.QueueRequest) (*kycv1.QueueResponse, error) {
	if _, err := s.operator(ctx); err != nil {
		return nil, err
	}
	items, err := s.Store.Queue(ctx)
	if err != nil {
		return nil, status.Error(codes.Internal, "could not read the queue")
	}
	response := &kycv1.QueueResponse{}
	for _, item := range items {
		response.Cases = append(response.Cases, operatorView(item))
	}
	return response, nil
}

func (s *Server) Decide(ctx context.Context, request *kycv1.DecideRequest) (*kycv1.Case, error) {
	operator, err := s.operator(ctx)
	if err != nil {
		return nil, err
	}
	actor := audit.Operator(operator, requestID(ctx), audit.TraceID(ctx))
	intent, err := toIntent(request)
	if err != nil {
		return nil, err
	}
	result, err := s.Store.RecordIntent(ctx, request.GetCaseId(), intent, actor)
	if errors.Is(err, sql.ErrNoRows) || errors.Is(err, store.ErrStale) {
		return nil, status.Error(codes.FailedPrecondition, "case is not waiting for review")
	}
	if errors.Is(err, approval.ErrSameOperator) {
		return nil, status.Error(codes.PermissionDenied, err.Error())
	}
	if err != nil {
		return nil, status.Error(codes.Internal, "could not record the decision")
	}
	// A proposal (or a rejected proposal) is not a decision yet: the review
	// workflow is signalled only once the decision is final.
	if result.Final && s.Temporal != nil {
		// The decision is already committed, so a failed signal is not an error for
		// the operator: the review workflow reloads stored decisions periodically.
		if err := s.Temporal.SignalWorkflow(ctx, request.GetCaseId(), "", "kycDecisionV1", request.GetApprove()); err != nil {
			log.Printf("kyc decision signal for case %s failed; workflow will pick it up on recheck: %v", request.GetCaseId(), err)
		}
	}
	return operatorView(result.Case), nil
}

func toIntent(request *kycv1.DecideRequest) (store.Intent, error) {
	intent := store.Intent{Approve: request.GetApprove(), ExpectedProposer: request.GetExpectedProposedBy()}
	switch request.GetAction() {
	case kycv1.DecideAction_DECIDE_ACTION_UNSPECIFIED:
		intent.ExpectedProposer = 0
	case kycv1.DecideAction_DECIDE_ACTION_APPROVE:
		intent.Kind = store.KindApprove
	case kycv1.DecideAction_DECIDE_ACTION_REJECT:
		intent.Kind = store.KindReject
	case kycv1.DecideAction_DECIDE_ACTION_WITHDRAW_PROPOSAL:
		intent.Kind = store.KindWithdraw
	case kycv1.DecideAction_DECIDE_ACTION_APPROVE_PROPOSAL:
		intent.Kind = store.KindApproveProposal
	case kycv1.DecideAction_DECIDE_ACTION_REJECT_PROPOSAL:
		intent.Kind = store.KindRejectProposal
	default:
		return intent, status.Error(codes.InvalidArgument, "unknown decision action")
	}
	return intent, nil
}

func (s *Server) operator(ctx context.Context) (int64, error) {
	customer, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return 0, err
	}
	if !s.Operators[customer] {
		return 0, status.Error(codes.PermissionDenied, "operations access is required")
	}
	return customer, nil
}

func requestID(ctx context.Context) string {
	if values := metadata.ValueFromIncomingContext(ctx, "x-request-id"); len(values) > 0 {
		return values[0]
	}
	return ""
}

// customerFacing hides the operator-only approval state: the applicant just sees
// a case that is still under review.
func customerFacing(item store.Case) store.Case {
	if item.Status == store.StatusPendingApproval {
		item.Status = "PENDING"
	}
	return item
}

func customerView(item store.Case) *kycv1.Case { return toProto(customerFacing(item)) }

// operatorView adds the pending four-eyes proposal; customer views never use it.
func operatorView(item store.Case) *kycv1.Case {
	view := toProto(item)
	if item.PendingApproval {
		view.PendingApproval = true
		view.ProposedBy = item.ProposedBy
		view.ProposedDecision = "APPROVE"
		view.ProposedAt = item.ProposedAt.UTC().Format(time.RFC3339)
	}
	return view
}

func toProto(item store.Case) *kycv1.Case {
	view := &kycv1.Case{Id: item.ID, CustomerId: item.CustomerID, FullName: item.FullName, DocumentReference: item.DocumentReference, Status: item.Status}
	if !item.SubmittedAt.IsZero() {
		view.SubmittedAt = item.SubmittedAt.UTC().Format(time.RFC3339)
	}
	return view
}
