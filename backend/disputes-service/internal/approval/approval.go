// Package approval holds the four-eyes policy for dispute resolutions.
//
// A resolution whose amount is above the configured threshold needs two different
// operators: one proposes it, another approves it. The disputes service does not
// receive the transaction amount from the transactions query (its proto carries no
// amount), so the amount is the figure the resolving operator declares on the
// resolution request. The policy therefore fails closed: when a threshold is
// configured and no amount is declared, the resolution is treated as above the
// threshold.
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
// (cents). Empty disables four-eyes; resolutions strictly above the amount need a
// second operator. A threshold of 0 therefore requires two operators for every
// resolution with a positive (or undeclared) amount.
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

// Required reports whether resolving with the declared amount needs a second
// operator. A nil amount is unknown and counts as above the threshold.
func (p Policy) Required(amountMinor *int64) bool {
	if !p.Enabled {
		return false
	}
	return amountMinor == nil || *amountMinor > p.ThresholdMinor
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
