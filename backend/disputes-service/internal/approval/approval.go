// Package approval holds the four-eyes policy for dispute resolutions.
//
// The threshold is applied to the authoritative transaction amount: the amount the
// transactions service reported when the dispute was opened, stored on the dispute.
// An operator-declared amount is never used to route an approval, because a declared
// low amount would bypass the control. When no authoritative amount is known (disputes
// opened before the amount was recorded, or a transactions service that could not
// state one) the policy fails closed and a second operator is required. The declared
// amountMinor on a resolve request stays informational and is recorded in the audit
// trail.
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
// (cents) of the disputed transaction's own currency. Empty disables four-eyes. A
// resolution of a dispute whose authoritative amount is at or above the threshold,
// or unknown, needs a second operator.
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

// Required reports whether a resolution needs a second operator, given the
// authoritative transaction amount in minor units (nil when unknown). A disabled
// policy never requires one; an unknown amount always does (fail closed).
func (p Policy) Required(authoritativeMinor *int64) bool {
	if !p.Enabled {
		return false
	}
	return authoritativeMinor == nil || *authoritativeMinor >= p.ThresholdMinor
}

// CheckApprover enforces that the approver is not the operator who proposed.
func CheckApprover(proposer, approver int64) error {
	if proposer == approver {
		return ErrSameOperator
	}
	return nil
}

// ErrSameOperator is returned when an operator tries to approve their own proposal.
var ErrSameOperator = errors.New("a different operator must approve this resolution")
