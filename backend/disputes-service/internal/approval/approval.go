// Package approval holds the four-eyes policy for dispute resolutions.
//
// The disputes service has no authoritative transaction amount (the transactions
// query proto carries none), and an operator-declared amount cannot be trusted to
// route approvals: a declared low amount would bypass the control. So when
// DISPUTES_FOUR_EYES_THRESHOLD_MINOR is set the policy fails closed: every
// resolution needs a second operator, whatever amount is declared. The declared
// amountMinor stays informational and is recorded in the audit trail. The
// threshold becomes meaningful once an authoritative amount is available from the
// transactions query (follow-up: add the amount to that proto).
package approval

import (
	"errors"
	"strconv"
	"strings"
)

// Policy is the dispute four-eyes configuration. The zero value is disabled.
type Policy struct {
	Enabled        bool
	ThresholdMinor int64
}

// ParseThreshold reads DISPUTES_FOUR_EYES_THRESHOLD_MINOR: an amount in minor units
// (cents). Empty disables four-eyes. When set, every resolution needs a second
// operator until an authoritative amount is available; the value is retained for
// that follow-up.
func ParseThreshold(value string) (Policy, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return Policy{}, nil
	}
	amount, err := strconv.ParseInt(value, 10, 64)
	if err != nil || amount < 0 {
		return Policy{}, errors.New("DISPUTES_FOUR_EYES_THRESHOLD_MINOR must be a non-negative integer number of minor units")
	}
	return Policy{Enabled: true, ThresholdMinor: amount}, nil
}

// Required reports whether a resolution needs a second operator. The declared
// amount is deliberately ignored (see the package comment): fail closed.
func (p Policy) Required(_ *int64) bool { return p.Enabled }

// CheckApprover enforces that the approver is not the operator who proposed.
func CheckApprover(proposer, approver int64) error {
	if proposer == approver {
		return ErrSameOperator
	}
	return nil
}

// ErrSameOperator is returned when an operator tries to approve their own proposal.
var ErrSameOperator = errors.New("a different operator must approve this resolution")
