package integration

import (
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/mock"
	"go.temporal.io/sdk/testsuite"
)

func TestJourneyOrdering(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	input := Input{User: "synthetic"}
	transfer := Transfer{From: 1, To: 2, ID: 3, UserID: 4}
	registered := env.OnActivity(a.Register, mock.Anything, input).Return(transfer.UserID, nil).Once()
	checking := env.OnActivity(a.CreateAccount, mock.Anything, input, "CHECKING", 100).Return(transfer.From, nil).Once().NotBefore(registered)
	savings := env.OnActivity(a.CreateAccount, mock.Anything, input, "SAVINGS", 20).Return(transfer.To, nil).Once().NotBefore(checking)
	unsubmitted := transfer
	unsubmitted.ID = 0
	commit := env.OnActivity(a.SubmitTransfer, mock.Anything, input, unsubmitted).Return(transfer.ID, nil).Once().NotBefore(savings)
	verify := env.OnActivity(a.Verify, mock.Anything, input, transfer).Return(BoundaryEvidence{Boundary: "Frontend ledger"}, nil).Once().NotBefore(commit)
	reject := env.OnActivity(a.Reject, mock.Anything, input, transfer).Return(nil).Once().NotBefore(verify)
	overdraftEvidence := env.OnActivity(a.Verify, mock.Anything, input, transfer).Return(BoundaryEvidence{Boundary: "Frontend ledger"}, nil).Once().NotBefore(reject)
	checks := env.OnActivity(a.VerifyChecks, mock.Anything, transfer).Return(nil).Once().NotBefore(overdraftEvidence)
	fraud := env.OnActivity(a.AssertFraudRejections, mock.Anything, input, transfer).Return(nil).Once().NotBefore(checks)
	fraudLedger := env.OnActivity(a.Verify, mock.Anything, input, transfer).Return(BoundaryEvidence{Boundary: "Frontend ledger"}, nil).Once().NotBefore(fraud)
	fraudEvidence := env.OnActivity(a.VerifyFraudRejections, mock.Anything, transfer).Return(BoundaryEvidence{Boundary: "Fraud and compliance"}, nil).Once().NotBefore(fraudLedger)
	kafka := env.OnActivity(a.VerifyKafka, mock.Anything, transfer).Return(BoundaryEvidence{Boundary: "Kafka"}, nil).Once().NotBefore(fraudEvidence)
	mongo := env.OnActivity(a.VerifyMongo, mock.Anything, transfer).Return(BoundaryEvidence{Boundary: "MongoDB"}, nil).Once().NotBefore(kafka)
	env.OnActivity(a.VerifyDeliveries, mock.Anything, transfer).Return(BoundaryEvidence{Boundary: "Delivery providers"}, nil).Once().NotBefore(mongo)
	env.RegisterDelayedCallback(func() { env.SignalWorkflow(Resume, nil) }, time.Second)
	env.ExecuteWorkflow(Journey, input)
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	env.AssertExpectations(t)
}

func TestJourneyStopsOnRegistrationFailure(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	input := Input{User: "synthetic"}
	env.OnActivity(a.Register, mock.Anything, input).Return(int64(0), errors.New("write outcome unknown")).Once()
	env.ExecuteWorkflow(Journey, input)
	if err := env.GetWorkflowError(); err == nil || !strings.Contains(err.Error(), "write outcome unknown") {
		t.Fatalf("expected registration failure, got %v", err)
	}
	env.AssertNotCalled(t, "Verify", mock.Anything, mock.Anything, mock.Anything)
	env.AssertNotCalled(t, "Reject", mock.Anything, mock.Anything, mock.Anything)
	env.AssertExpectations(t)
}

func TestJourneyStopsOnAmbiguousTransfer(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	input := Input{User: "synthetic"}
	transfer := Transfer{UserID: 4, From: 1, To: 2}
	env.OnActivity(a.Register, mock.Anything, input).Return(transfer.UserID, nil).Once()
	env.OnActivity(a.CreateAccount, mock.Anything, input, "CHECKING", 100).Return(transfer.From, nil).Once()
	env.OnActivity(a.CreateAccount, mock.Anything, input, "SAVINGS", 20).Return(transfer.To, nil).Once()
	env.OnActivity(a.SubmitTransfer, mock.Anything, input, transfer).
		Return(int64(0), errors.New("transfer outcome unknown")).Once()

	env.ExecuteWorkflow(Journey, input)
	if err := env.GetWorkflowError(); err == nil || !strings.Contains(err.Error(), "transfer outcome unknown") {
		t.Fatalf("expected ambiguous transfer failure, got %v", err)
	}
	env.AssertNotCalled(t, "Verify", mock.Anything, mock.Anything, mock.Anything)
	env.AssertExpectations(t)
}

// sequence mocks activities that the workflow must call once each, in the order declared.
type sequence struct {
	env  *testsuite.TestWorkflowEnvironment
	a    *Activities
	last *testsuite.MockCallWrapper
}

func newSequence() *sequence {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	return &sequence{env: env, a: a}
}

func (s *sequence) expect(call *testsuite.MockCallWrapper) {
	call = call.Once()
	if s.last != nil {
		call = call.NotBefore(s.last)
	}
	s.last = call
}

// step mocks an activity that succeeds. A nil result is for activities that only return an error.
func (s *sequence) step(activity any, result any, args ...any) {
	call := s.env.OnActivity(activity, append([]any{mock.Anything}, args...)...)
	if result == nil {
		s.expect(call.Return(nil))
		return
	}
	s.expect(call.Return(result, nil))
}

// fail mocks an activity that returns err; a nil zero is for activities that only return an error.
func (s *sequence) fail(activity any, zero any, err error, args ...any) {
	call := s.env.OnActivity(activity, append([]any{mock.Anything}, args...)...)
	if zero == nil {
		s.expect(call.Return(err))
		return
	}
	s.expect(call.Return(zero, err))
}

func (s *sequence) passes(t *testing.T, workflow any, input Input) {
	t.Helper()
	s.env.ExecuteWorkflow(workflow, input)
	if err := s.env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	s.env.AssertExpectations(t)
}

func (s *sequence) failsWith(t *testing.T, workflow any, input Input, message string) {
	t.Helper()
	s.env.ExecuteWorkflow(workflow, input)
	if err := s.env.GetWorkflowError(); err == nil || !strings.Contains(err.Error(), message) {
		t.Fatalf("expected %q, got %v", message, err)
	}
	s.env.AssertExpectations(t)
}

func TestRecoveryJourneyOrdering(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	transfer := Transfer{UserID: 1, From: 2, To: 3}
	s.step(s.a.Register, transfer.UserID, input)
	s.step(s.a.CreateAccount, transfer.From, input, "CHECKING", 100)
	s.step(s.a.CreateAccount, transfer.To, input, "SAVINGS", 20)
	s.step(s.a.ControlConsumer, nil, "stop")
	s.step(s.a.SubmitTransfer, int64(4), input, transfer)
	transfer.ID = 4
	s.step(s.a.VerifyKafka, BoundaryEvidence{Boundary: "Kafka"}, transfer)
	s.step(s.a.ControlConsumer, nil, "start")
	s.step(s.a.VerifyCommittedOffset, "offset 1", 1)
	s.step(s.a.RestartBroker, nil)
	s.step(s.a.VerifyCommittedOffset, "offset 1", 1)
	s.step(s.a.ControlConsumer, nil, "restart")
	s.step(s.a.PublishDuplicate, nil, transfer)
	s.step(s.a.VerifyCommittedOffset, "offset 2", 2)
	s.step(s.a.VerifyMongo, BoundaryEvidence{Boundary: "MongoDB"}, transfer)
	s.step(s.a.VerifyDeliveries, BoundaryEvidence{Boundary: "Delivery providers"}, transfer)
	s.passes(t, RecoveryJourney, input)
}

func TestAIJourneyOrdering(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	s.step(s.a.VerifyAIProviders, nil)
	for _, mode := range []string{"success", "partial", "failure"} {
		s.step(s.a.VerifyAIChat, BoundaryEvidence{Boundary: "AI " + mode}, input, mode)
	}
	s.passes(t, AIJourney, input)
}

func TestStatementJourneyOrdering(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	const key = "statements/account-2/export.json"
	s.step(s.a.Register, int64(1), input)
	s.step(s.a.CreateAccount, int64(2), input, "SAVINGS", 40)
	s.step(s.a.ExportStatement, key, input, int64(2))
	s.step(s.a.VerifyStoredStatement, BoundaryEvidence{Boundary: "S3 statement"}, key, int64(1), int64(2))
	s.passes(t, StatementJourney, input)
}

func TestStatementJobJourneyOrdering(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	other := Input{User: "syntheticb"}
	const accountID = int64(2)
	deposit := ledgerEntry{ID: 3, UserID: 1, ToAccountID: accountID, Type: "DEPOSIT", Status: "COMPLETED", Amount: statementDeposit}
	completed := periodJob{ID: "00000000-0000-4000-8000-000000000001"}
	queued := periodJob{ID: "00000000-0000-4000-8000-000000000002"}
	movement := ledgerMovement{"/api/v1/transactions/deposit", "DEPOSIT", statementDeposit}
	s.step(s.a.Register, int64(1), input)
	s.step(s.a.Register, int64(9), other)
	s.step(s.a.CreateAccount, accountID, input, "CHECKING", statementOpening)
	s.step(s.a.MoveFunds, deposit, input, accountID, movement)
	s.step(s.a.CreatePeriodStatementJob, completed, input, accountID)
	s.step(s.a.AwaitStatementJob, nil, input, accountID, completed.ID, "READY", int(statementJobLimit.Seconds()))
	s.step(s.a.VerifyPeriodStatement, BoundaryEvidence{Boundary: "Period statement job"}, input, accountID, completed, statementOpening, deposit)
	s.step(s.a.AssertForeignStatementJob, nil, other, accountID, completed.ID)
	s.step(s.a.ControlStatementWorker, nil, "stop")
	s.step(s.a.CreatePeriodStatementJob, queued, input, accountID)
	s.step(s.a.AssertStatementJobQueued, nil, input, accountID, queued.ID)
	s.step(s.a.ControlStatementWorker, nil, "start")
	s.step(s.a.AwaitStatementJob, nil, input, accountID, queued.ID, "READY", int(statementRecoveryLimit.Seconds()))
	s.step(s.a.VerifyPeriodStatement, BoundaryEvidence{Boundary: "Period statement job"}, input, accountID, queued, statementOpening, deposit)
	s.passes(t, StatementJobJourney, input)
}

func TestStatementJobJourneyStopsWhenJobFails(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	const accountID = int64(2)
	job := periodJob{ID: "00000000-0000-4000-8000-000000000001"}
	s.step(s.a.Register, int64(1), input)
	s.step(s.a.Register, int64(9), Input{User: "syntheticb"})
	s.step(s.a.CreateAccount, accountID, input, "CHECKING", statementOpening)
	s.step(s.a.MoveFunds, ledgerEntry{ID: 3}, input, accountID, ledgerMovement{"/api/v1/transactions/deposit", "DEPOSIT", statementDeposit})
	s.step(s.a.CreatePeriodStatementJob, job, input, accountID)
	s.fail(s.a.AwaitStatementJob, nil, errors.New("statement job ended as FAILED"), input, accountID, job.ID, "READY", int(statementJobLimit.Seconds()))
	s.failsWith(t, StatementJobJourney, input, "statement job ended as FAILED")
	// Nothing after the failed wait may run: no download and no worker control.
	s.env.AssertNotCalled(t, "VerifyPeriodStatement", mock.Anything, mock.Anything, mock.Anything, mock.Anything, mock.Anything, mock.Anything)
	s.env.AssertNotCalled(t, "ControlStatementWorker", mock.Anything, mock.Anything)
}

func TestKYCCardsJourneyOrdering(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	operator := Input{User: "syntheticop"}
	rejected := Input{User: "syntheticb"}
	secondOperator, queued := Input{User: "syntheticop2"}, Input{User: "syntheticc"}
	const userID, rejectedID, accountID, otherAccountID, queuedID = int64(2), int64(3), int64(4), int64(5), int64(6)
	waiting := kycCase{ID: "case-waiting", CustomerID: "6", DocumentReference: kycDocument, Status: "PENDING"}
	highRisk := kycCase{ID: "case-high-risk", CustomerID: "3", DocumentReference: kycFourEyesReference, Status: "PENDING"}
	review := kycCase{ID: "case-review", CustomerID: "2", DocumentReference: "REVIEW", Status: "PENDING"}
	approved := review
	approved.Status = "APPROVED"
	refused := kycCase{ID: "case-reject", CustomerID: "3", DocumentReference: "REJECT", Status: "PENDING"}
	card := cardRecord{Token: "card-token", AccountID: "4", LastFour: "1234"}
	charge := cardAuthorization{ID: "auth-1", CardToken: card.Token, Approved: true, Reason: cardsApprovalReason, Amount: cardsAuthorization, Merchant: "COFFEE"}
	s.step(s.a.Register, int64(1), operator)
	s.step(s.a.Register, int64(7), secondOperator)
	s.step(s.a.Register, userID, input)
	s.step(s.a.Register, rejectedID, rejected)
	s.step(s.a.Register, queuedID, queued)
	s.step(s.a.AwaitKYCServices, nil, input, 90)
	s.step(s.a.AssertKYCOperator, nil, operator, input)
	s.step(s.a.CreateAccount, accountID, input, "CHECKING", cardsAccountBalance)
	s.step(s.a.CreateAccount, otherAccountID, rejected, "CHECKING", 10)
	s.step(s.a.AssertCardRequiresKYC, nil, input, accountID, "NONE")
	s.step(s.a.ApplyKYC, review, input, userID, "REVIEW")
	s.step(s.a.AssertKYCPending, nil, input, operator, review, accountID)
	s.step(s.a.DecideKYC, approved, operator, review, true)
	s.step(s.a.AwaitKYCStatus, nil, input, "APPROVED", int(kycReviewLimit.Seconds()))
	s.step(s.a.IssueCard, card, input, accountID)
	s.step(s.a.AssertCardOnForeignAccount, nil, input, otherAccountID)
	s.step(s.a.VerifyCardList, nil, input, rejected, card)
	s.step(s.a.AuthorizeCard, charge, input, card, cardsChargeKey, cardsAuthorization, "COFFEE", true, cardsApprovalReason)
	s.step(s.a.AssertAccountBalance, nil, input, accountID, cardsAccountBalance-10)
	s.step(s.a.AssertAuthorizationReplay, nil, input, card, cardsChargeKey, charge)
	s.step(s.a.AuthorizeCard, cardAuthorization{ID: "auth-2"}, input, card, "kyc-cards-decline", cardsOverLimit, "COFFEE", false, cardsLimitDecline)
	s.step(s.a.AssertAccountBalance, nil, input, accountID, cardsAccountBalance-10)
	s.step(s.a.ApplyKYC, refused, rejected, rejectedID, "REJECT")
	s.step(s.a.AwaitKYCStatus, nil, rejected, "REJECTED", int(kycReviewLimit.Seconds()))
	s.step(s.a.AssertCardRequiresKYC, nil, rejected, otherAccountID, "REJECTED")
	s.step(s.a.AssertDecideConflict, nil, operator, []kycCase{approved, refused})
	s.step(s.a.ControlKYCWorker, nil, "stop")
	s.step(s.a.ApplyKYC, waiting, queued, queuedID, kycDocument)
	s.step(s.a.AssertKYCWaiting, nil, queued, operator, waiting)
	s.step(s.a.ControlKYCWorker, nil, "start")
	s.step(s.a.AwaitKYCStatus, nil, queued, "APPROVED", int(kycReviewLimit.Seconds()))
	s.step(s.a.ApplyKYC, highRisk, rejected, rejectedID, kycFourEyesReference)
	s.step(s.a.AssertKYCNeedsSecondOperator, nil, rejected, operator, highRisk)
	s.step(s.a.DecideKYC, highRisk, secondOperator, highRisk, true)
	s.step(s.a.AwaitKYCStatus, nil, rejected, "APPROVED", int(kycReviewLimit.Seconds()))
	s.passes(t, KYCCardsJourney, input)
}

func TestKYCCardsJourneyStopsWhenOperatorIsMisconfigured(t *testing.T) {
	s := newSequence()
	input := Input{User: "synthetic"}
	operator := Input{User: "syntheticop"}
	s.step(s.a.Register, int64(1), operator)
	s.step(s.a.Register, int64(4), Input{User: "syntheticop2"})
	s.step(s.a.Register, int64(2), input)
	s.step(s.a.Register, int64(3), Input{User: "syntheticb"})
	s.step(s.a.Register, int64(5), Input{User: "syntheticc"})
	s.step(s.a.AwaitKYCServices, nil, input, 90)
	s.fail(s.a.AssertKYCOperator, nil, errors.New("operator is not in KYC_OPERATOR_IDS"), operator, input)
	s.failsWith(t, KYCCardsJourney, input, "operator is not in KYC_OPERATOR_IDS")
	s.env.AssertNotCalled(t, "CreateAccount", mock.Anything, mock.Anything, mock.Anything, mock.Anything)
	s.env.AssertNotCalled(t, "ApplyKYC", mock.Anything, mock.Anything, mock.Anything, mock.Anything)
}
