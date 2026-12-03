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
	"regexp"
	"strconv"
	"strings"
)

// Policy is the dispute four-eyes configuration. The zero value is disabled.
type Policy struct {
	Enabled        bool
	ThresholdMinor int64
	// Currency is the ISO 4217 code the threshold is expressed in. Empty skips the
	// currency check (tests only); the service always sets it (DefaultCurrency).
	Currency string
}

// DefaultCurrency matches transactions-service's limits currency default
// (transactions.limits.currency).
const DefaultCurrency = "AUD"

var currencyCode = regexp.MustCompile(`^[A-Z]{3}$`)

// WithCurrency sets the currency the threshold is expressed in
// (DISPUTES_FOUR_EYES_CURRENCY). Empty selects DefaultCurrency.
func (p Policy) WithCurrency(code string) (Policy, error) {
	code = strings.ToUpper(strings.TrimSpace(code))
	if code == "" {
		code = DefaultCurrency
	}
	if !currencyCode.MatchString(code) {
		return Policy{}, errors.New("DISPUTES_FOUR_EYES_CURRENCY must be a three-letter ISO 4217 code")
	}
	p.Currency = code
	return p, nil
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
// authoritative transaction amount in minor units and its currency (nil when
// unknown). A disabled policy never requires one. An unknown amount, or an amount
// in a currency other than the threshold's, always does (fail closed): minor units
// of different currencies are not comparable.
func (p Policy) Required(authoritativeMinor *int64, currency *string) bool {
	if !p.Enabled || authoritativeMinor == nil {
		return p.Enabled
	}
	if p.Currency != "" && (currency == nil || *currency != p.Currency) {
		return true
	}
	return *authoritativeMinor >= p.ThresholdMinor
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
