package integration

import (
	"testing"

	"github.com/stretchr/testify/mock"
	"go.temporal.io/sdk/testsuite"
)

// The gateway and lifecycle-event activities run last so the earlier journeys keep their order.
func TestIdentityJourneyRunsGatewayChecksLast(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	input := Input{User: "synthetic"}
	other := Input{User: "syntheticb"}
	env.OnActivity(a.AssertAvailability, mock.Anything, mock.Anything, mock.Anything).Return(nil).Times(4)
	env.OnActivity(a.Register, mock.Anything, mock.Anything).Return(int64(1), nil).Times(2)
	env.OnActivity(a.AssertLoginAndProfile, mock.Anything, mock.Anything, mock.Anything).Return(nil).Times(2)
	conflicts := env.OnActivity(a.AssertIdentityConflicts, mock.Anything, input).Return(nil).Once()
	account := env.OnActivity(a.CreateAccount, mock.Anything, other, "CHECKING", 10).Return(int64(9), nil).Once().NotBefore(conflicts)
	authentication := env.OnActivity(a.AssertGatewayAuthentication, mock.Anything, input).
		Return(BoundaryEvidence{Boundary: "Gateway authentication"}, nil).Once().NotBefore(account)
	boundary := env.OnActivity(a.AssertGatewayIdentityBoundary, mock.Anything, input, int64(9)).
		Return(BoundaryEvidence{Boundary: "Gateway identity"}, nil).Once().NotBefore(authentication)
	env.OnActivity(a.AssertGatewayRateLimit, mock.Anything, input).
		Return(BoundaryEvidence{Boundary: "Gateway rate limit"}, nil).Once().NotBefore(boundary)
	env.ExecuteWorkflow(IdentityJourney, input)
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	var evidence []BoundaryEvidence
	if err := env.GetWorkflowResult(&evidence); err != nil {
		t.Fatal(err)
	}
	if len(evidence) != 4 || evidence[0].Boundary != "Frontend identity" || evidence[3].Boundary != "Gateway rate limit" {
		t.Fatalf("unexpected identity evidence: %+v", evidence)
	}
	env.AssertExpectations(t)
}

func TestLedgerJourneyVerifiesLifecycleEventsLast(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	a := &Activities{}
	env.RegisterActivity(a)
	input := Input{User: "synthetic"}
	env.OnActivity(a.Register, mock.Anything, mock.Anything).Return(int64(1), nil).Times(2)
	env.OnActivity(a.CreateAccount, mock.Anything, mock.Anything, mock.Anything, mock.Anything).Return(int64(5), nil).Times(5)
	env.OnActivity(a.MoveFunds, mock.Anything, mock.Anything, mock.Anything, mock.Anything).Return(ledgerEntry{ID: 1}, nil).Times(len(ledgerMovements))
	env.OnActivity(a.RejectWithdrawal, mock.Anything, mock.Anything, mock.Anything).Return(nil).Once()
	env.OnActivity(a.AssertSettledConflict, mock.Anything, mock.Anything, mock.Anything).Return(nil).Once()
	env.OnActivity(a.VerifyAccounts, mock.Anything, mock.Anything, mock.Anything, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	env.OnActivity(a.VerifyLedger, mock.Anything, mock.Anything, mock.Anything, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	env.OnActivity(a.VerifyPayments, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	env.OnActivity(a.VerifyFinancialEnrichment, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	env.OnActivity(a.SeedPendingTransaction, mock.Anything, mock.Anything, mock.Anything).Return(int64(3), nil).Once()
	env.OnActivity(a.AssertConditionalCancellation, mock.Anything, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	env.OnActivity(a.VerifyAccountTypeUpdate, mock.Anything, mock.Anything, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	lifecycle := env.OnActivity(a.VerifyAccountLifecycle, mock.Anything, mock.Anything, mock.Anything).Return(BoundaryEvidence{}, nil).Once()
	records := []movementRecord{{ID: "11111111-1111-4111-8111-111111111111", Type: "DEPOSIT", Amount: "12.50", Status: "POSTED", To: 5}}
	submit := env.OnActivity(a.SubmitLifecycleMovements, mock.Anything, input, int64(5), int64(5)).Return(records, nil).Once().NotBefore(lifecycle)
	env.OnActivity(a.VerifyMovementLifecycleEvents, mock.Anything, records).
		Return(BoundaryEvidence{Boundary: "Kafka movement lifecycle"}, nil).Once().NotBefore(submit)
	env.ExecuteWorkflow(LedgerJourney, input)
	if err := env.GetWorkflowError(); err != nil {
		t.Fatal(err)
	}
	var evidence []BoundaryEvidence
	if err := env.GetWorkflowResult(&evidence); err != nil {
		t.Fatal(err)
	}
	if len(evidence) != 8 || evidence[7].Boundary != "Kafka movement lifecycle" {
		t.Fatalf("unexpected ledger evidence: %+v", evidence)
	}
	env.AssertExpectations(t)
}
