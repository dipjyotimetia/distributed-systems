package fraud

import (
	"context"
	"math"
	"regexp"
	"strings"
	"time"

	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/metrics"
)

// Checker implements fraudv1.FraudCheckerServer.
type Checker struct {
	fraudv1.UnimplementedFraudCheckerServer
	// Vendors are the optional external providers (see VendorsFromEnv). With none configured,
	// requests are scored on the rules alone.
	Vendors Vendors
}

// highRiskMCCs are merchant category codes (ISO 18245) that warrant
// external provider verification (Sift / Stripe Radar / MaxMind) on top of
// rule-based scoring. Low-risk categories are scored on the rule engine
// alone to keep p99 latency down and reduce per-txn provider cost.
var highRiskMCCs = map[string]string{
	"5812": "restaurants",
	"5912": "drug-stores",
	"5732": "consumer-electronics",
	"7995": "gambling",
	"5410": "grocery-stores",
}

// prohibitedMCCs are ISO 18245 categories this bank does not acquire. The
// decline stands even when no external vendor is configured. 7995 is also
// high-risk, so a configured vendor is still asked only when the rules approve.
var prohibitedMCCs = map[string]string{
	"7995": "Gambling merchant",
}

// merchantCategory is an ISO 18245 code. An empty category is allowed: deposits
// and some internal movements have no merchant.
var merchantCategory = regexp.MustCompile(`^[0-9]{4}$`)

// CheckTransaction applies rule-based fraud detection and records metrics.
func (c *Checker) CheckTransaction(ctx context.Context, req *fraudv1.TransactionRequest) (*fraudv1.FraudCheckResponse, error) {
	start := time.Now()
	resp := evaluate(req)

	// Escalate only high-risk merchant categories that the rules approved.
	// A rule decline is final, so a prohibited or over-limit payment does not
	// spend a vendor call.
	_, escalate := highRiskMCCs[categoryOf(req)]
	var results []ExternalResult
	if escalate && resp.GetApproved() {
		results = c.Vendors.fanOut(ctx, req)
	}

	// allFailed is only possible when vendors are configured: missing vendors never decline.
	allFailed := len(results) > 0
	for _, r := range results {
		if r.OK() {
			allFailed = false
			if resp.GetApproved() && r.Score >= vendorDeclineScore {
				resp = &fraudv1.FraudCheckResponse{Approved: false, RiskScore: r.Score, Reason: "external-high-risk:" + r.Provider}
			}
		}
	}

	// Medium-risk transactions that pass rule-based scoring still need
	// external provider verification. Reject them when all configured providers are down.
	if allFailed && resp.GetApproved() && resp.GetRiskScore() > 0.3 {
		resp = &fraudv1.FraudCheckResponse{
			Approved:  false,
			RiskScore: resp.GetRiskScore() + 0.3,
			Reason:    "external-verification-unavailable",
		}
	}

	metrics.Observe(resp.GetApproved(), resp.GetReason(), time.Since(start), float64(resp.GetRiskScore()))
	return resp, nil
}

// evaluate runs the rule-based scoring with a small artificial delay to
// simulate real fraud-check latency.
func evaluate(req *fraudv1.TransactionRequest) *fraudv1.FraudCheckResponse {
	time.Sleep(7 * time.Millisecond)

	amount := req.GetAmount()
	if math.IsNaN(amount) || math.IsInf(amount, 0) || amount <= 0 {
		return decision(false, 1, "Invalid amount")
	}
	mcc := categoryOf(req)
	if mcc != "" && !merchantCategory.MatchString(mcc) {
		return decision(false, 1, "Invalid merchant category")
	}
	if reason, prohibited := prohibitedMCCs[mcc]; prohibited {
		return decision(false, 0.95, reason)
	}

	switch {
	case amount > 1000:
		return decision(false, 0.9, "Amount exceeds limit")

	case req.GetTransactionType() == "WITHDRAWAL" && amount > 500:
		return decision(false, 0.7, "High withdrawal amount")

	default:
		score := amount / 2000
		if score > 0.5 {
			score = 0.5
		}
		return decision(true, score, "OK")
	}
}

// categoryOf is the request's merchant category with surrounding whitespace
// removed. The rules and the vendor escalation both use it, so " 5812" is
// screened the same way as "5812".
func categoryOf(req *fraudv1.TransactionRequest) string {
	return strings.TrimSpace(req.GetMerchantCategory())
}

func decision(approved bool, score float64, reason string) *fraudv1.FraudCheckResponse {
	return &fraudv1.FraudCheckResponse{Approved: approved, RiskScore: score, Reason: reason}
}
