package cases

import (
	"errors"
	"strings"
	"time"
)

type Evidence struct {
	ID          string     `json:"id"`
	Prompt      string     `json:"prompt"`
	RequestedBy int64      `json:"requestedBy"`
	RequestedAt time.Time  `json:"requestedAt"`
	Response    *string    `json:"response,omitempty"`
	RespondedBy *int64     `json:"respondedBy,omitempty"`
	RespondedAt *time.Time `json:"respondedAt,omitempty"`
	Deadline    time.Time  `json:"deadline"`
	ClosedAt    *time.Time `json:"closedAt,omitempty"`
}

// PendingResolution is a resolution proposed by one operator that is waiting for a
// different operator to approve it (four-eyes). ProposedBy is not serialised to
// customers; operator views receive it through the OpenAPI contract.
type PendingResolution struct {
	Resolution  string    `json:"resolution"`
	ProposedBy  int64     `json:"proposedBy"`
	ProposedAt  time.Time `json:"proposedAt"`
	AmountMinor *int64    `json:"amountMinor,omitempty"`
}

// Amount is the authoritative amount of the disputed transaction, as stated by the
// transactions service when the dispute was opened: integer minor units of Currency.
type Amount struct {
	MinorUnits int64
	Currency   string
}

type Case struct {
	Pending            *PendingResolution `json:"pendingResolution,omitempty"`
	EvidenceEnabled    bool               `json:"evidenceEnabled"`
	InvestigationStage string             `json:"investigationStage"`
	Evidence           *Evidence          `json:"evidenceRequest,omitempty"`
	ID                 int64              `json:"id"`
	TransferID         int64              `json:"transferId"`
	Reason             string             `json:"reason"`
	// ReasonCode classifies the customer's claim. Empty when they did not choose one.
	ReasonCode  string     `json:"reasonCode,omitempty"`
	Status      string     `json:"status"`
	CreatedAt   time.Time  `json:"createdAt"`
	EscalatedAt *time.Time `json:"escalatedAt,omitempty"`
	ResolvedAt  *time.Time `json:"resolvedAt,omitempty"`
	ResolvedBy  *int64     `json:"-"`
	Resolution  *string    `json:"resolution,omitempty"`
	AiDraft     any        `json:"aiDraft,omitempty"`
	// AmountMinor and Currency are the authoritative transaction amount (see Amount).
	// Absent for disputes opened before the amount was recorded.
	AmountMinor *int64  `json:"amountMinor,omitempty"`
	Currency    *string `json:"currency,omitempty"`
}

var ErrConflict = errors.New("case command conflicts with current state")

// ReasonCodes are the classifications a customer can put on a dispute.
var ReasonCodes = map[string]struct{}{
	"UNAUTHORIZED":     {},
	"DUPLICATE":        {},
	"NOT_RECEIVED":     {},
	"NOT_AS_DESCRIBED": {},
	"CANCELLED":        {},
	"OTHER":            {},
}

// NormalizeReasonCode accepts a blank code or one of ReasonCodes.
func NormalizeReasonCode(raw string) (string, error) {
	code := strings.ToUpper(strings.TrimSpace(raw))
	if code == "" {
		return "", nil
	}
	if _, ok := ReasonCodes[code]; !ok {
		return "", errors.New("unknown dispute reason code")
	}
	return code, nil
}

// Stage derives the investigation phase independently of escalation.
func (c Case) Stage() string {
	switch {
	case c.Status == "RESOLVED" || c.Status == "WITHDRAWN":
		return "CLOSED"
	case c.Pending != nil:
		return "AWAITING_APPROVAL"
	case c.Evidence != nil && c.Evidence.ClosedAt == nil:
		return "WAITING_FOR_EVIDENCE"
	default:
		return "OPERATOR_REVIEW"
	}
}

// CustomerView removes operator-only approval state, so a customer sees an
// ordinary case that is still under operator review.
func (c Case) CustomerView() Case {
	c.Pending = nil
	c.InvestigationStage = c.Stage()
	return c
}
