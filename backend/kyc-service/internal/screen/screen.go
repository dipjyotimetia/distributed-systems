package screen

import (
	"regexp"
	"strings"
)

// Outcome is the legacy screener. Workflow histories recorded before the Screen
// activity call it inline, so its results must stay stable: REJECT and REVIEW are
// exact reference words and every other reference is approved.
func Outcome(reference string) string {
	switch strings.ToUpper(strings.TrimSpace(reference)) {
	case "REJECT":
		return "REJECTED"
	case "REVIEW":
		return "REVIEW"
	default:
		return "APPROVED"
	}
}

// documentID is an issuing-country code plus a 6 to 12 digit document number.
var documentID = regexp.MustCompile(`^[A-Z]{2}[0-9]{6,12}$`)

// Assess is the screener the Screen activity runs. A structured document id is
// approved. An explicit REJECT reference is declined. Every other reference,
// including REVIEW, waits for an operator.
func Assess(reference string) string {
	reference = strings.ToUpper(strings.TrimSpace(reference))
	switch {
	case documentID.MatchString(reference):
		return "APPROVED"
	case reference == "REJECT":
		return "REJECTED"
	default:
		return "REVIEW"
	}
}
