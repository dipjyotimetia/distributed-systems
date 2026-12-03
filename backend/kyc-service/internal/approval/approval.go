// Package approval holds the four-eyes rules for KYC operator decisions.
//
// A KYC case carries no numeric risk score, so risk is a configurable rule over
// the case's document reference (the field the screener already keys on). A
// reference listed in KYC_FOUR_EYES_REFERENCES is high risk: approving it takes
// two different operators. Rejections never need a second operator, because
// declining is the conservative outcome.
package approval

import (
	"errors"
	"sort"
	"strings"
)

// ErrSameOperator is returned when an operator tries to approve their own proposal.
var ErrSameOperator = errors.New("a different operator must approve this decision")

// Rule decides which cases need a second operator.
type Rule struct{ highRisk map[string]bool }

// ParseRule reads a comma-separated list of document references (case
// insensitive). An empty list disables four-eyes approval.
func ParseRule(list string) Rule {
	rule := Rule{highRisk: map[string]bool{}}
	for _, item := range strings.Split(list, ",") {
		if item = strings.ToUpper(strings.TrimSpace(item)); item != "" {
			rule.highRisk[item] = true
		}
	}
	return rule
}

// HighRisk reports whether the document reference is classed as high risk.
func (r Rule) HighRisk(reference string) bool {
	return r.highRisk[strings.ToUpper(strings.TrimSpace(reference))]
}

// References lists the high-risk document references, upper-cased.
func (r Rule) References() []string {
	list := make([]string, 0, len(r.highRisk))
	for reference := range r.highRisk {
		list = append(list, reference)
	}
	sort.Strings(list)
	return list
}

// ApprovalNeedsSecondOperator reports whether a decision needs a second
// operator: only approvals of high-risk cases do.
func (r Rule) ApprovalNeedsSecondOperator(reference string, approve bool) bool {
	return approve && r.HighRisk(reference)
}

// CheckApprover enforces that the approver is not the operator who proposed.
func CheckApprover(proposer, approver int64) error {
	if proposer == approver {
		return ErrSameOperator
	}
	return nil
}
