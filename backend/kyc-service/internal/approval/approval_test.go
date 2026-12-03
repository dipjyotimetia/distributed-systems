package approval

import (
	"errors"
	"testing"
)

func TestRuleParsing(t *testing.T) {
	rule := ParseRule(" review-high , PEP,, ")
	for _, reference := range []string{"REVIEW-HIGH", "review-high", " pep "} {
		if !rule.HighRisk(reference) {
			t.Errorf("%q should be high risk", reference)
		}
	}
	for _, reference := range []string{"REVIEW", "", "PEPX"} {
		if rule.HighRisk(reference) {
			t.Errorf("%q should not be high risk", reference)
		}
	}
	if ParseRule("").HighRisk("REVIEW") {
		t.Error("an empty rule must disable four-eyes")
	}
}

func TestOnlyApprovalsOfHighRiskNeedSecondOperator(t *testing.T) {
	rule := ParseRule("PEP")
	if !rule.ApprovalNeedsSecondOperator("pep", true) {
		t.Error("high-risk approval must need a second operator")
	}
	if rule.ApprovalNeedsSecondOperator("pep", false) {
		t.Error("rejections must not need a second operator")
	}
	if rule.ApprovalNeedsSecondOperator("REVIEW", true) {
		t.Error("standard-risk approval must not need a second operator")
	}
}

func TestSameOperatorCannotApprove(t *testing.T) {
	if err := CheckApprover(7, 7); !errors.Is(err, ErrSameOperator) {
		t.Fatalf("same operator: %v", err)
	}
	if err := CheckApprover(7, 8); err != nil {
		t.Fatalf("different operator: %v", err)
	}
}
