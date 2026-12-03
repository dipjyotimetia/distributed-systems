package cases

import (
	"testing"
	"time"
)

func TestPendingResolutionStageAndCustomerView(t *testing.T) {
	pending := Case{Status: "OPEN", Pending: &PendingResolution{Resolution: "Refund", ProposedBy: 8, ProposedAt: time.Now()}}
	if pending.Stage() != "AWAITING_APPROVAL" {
		t.Fatalf("operator stage %s", pending.Stage())
	}
	view := pending.CustomerView()
	if view.Pending != nil || view.InvestigationStage != "OPERATOR_REVIEW" {
		t.Fatalf("customer view leaks the proposal: %+v", view)
	}
	if pending.Pending == nil {
		t.Fatal("CustomerView must not modify the original case")
	}
	resolved := Case{Status: "RESOLVED", Pending: pending.Pending}
	if resolved.Stage() != "CLOSED" {
		t.Fatalf("resolved stage %s", resolved.Stage())
	}
}
