package fraud

import (
	"context"
	"math"
	"testing"

	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/metrics"

	"github.com/prometheus/client_golang/prometheus/testutil"
)

func TestCheckTransaction(t *testing.T) {
	cases := []struct {
		name         string
		amount       float64
		txType       string
		mcc          string
		wantApproved bool
		wantReason   string
	}{
		{"over limit", 1500, "DEPOSIT", "", false, "Amount exceeds limit"},
		{"card purchase over limit", 1200, "CARD_PURCHASE", "5411", false, "Amount exceeds limit"},
		{"high withdrawal", 600, "WITHDRAWAL", "", false, "High withdrawal amount"},
		{"withdrawal at the cap", 500, "WITHDRAWAL", "", true, "OK"},
		{"normal", 100, "DEPOSIT", "", true, "OK"},
		{"zero amount", 0, "DEPOSIT", "", false, "Invalid amount"},
		{"negative amount", -20, "TRANSFER", "", false, "Invalid amount"},
		{"non-finite amount", math.NaN(), "DEPOSIT", "", false, "Invalid amount"},
		{"short merchant category", 40, "CARD_PURCHASE", "541", false, "Invalid merchant category"},
		{"gambling under the cap", 80, "CARD_PURCHASE", "7995", false, "Gambling merchant"},
		{"gambling over the cap", 1500, "CARD_PURCHASE", "7995", false, "Gambling merchant"},
		{"empty merchant category", 40, "DEPOSIT", "  ", true, "OK"},
		{"padded merchant category", 40, "CARD_PURCHASE", " 5812", true, "OK"},
	}

	c := &Checker{}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			resp, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{
				Amount:           tc.amount,
				TransactionType:  tc.txType,
				MerchantCategory: tc.mcc,
			})
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			if resp.GetApproved() != tc.wantApproved {
				t.Errorf("approved = %v, want %v", resp.GetApproved(), tc.wantApproved)
			}
			if resp.GetReason() != tc.wantReason {
				t.Errorf("reason = %q, want %q", resp.GetReason(), tc.wantReason)
			}
		})
	}
}

func TestLimitsFromEnv(t *testing.T) {
	t.Setenv("FRAUD_MAX_AMOUNT", "20000")
	t.Setenv("FRAUD_MAX_WITHDRAWAL", "")
	limits, err := LimitsFromEnv()
	if err != nil || limits != (Limits{Amount: 20000, Withdrawal: 500}) {
		t.Fatalf("limits = %+v, %v", limits, err)
	}
	c := &Checker{Limits: limits}
	for _, tc := range []struct {
		amount float64
		txType string
		want   string
	}{
		{2400, "TRANSFER", "OK"},
		{20000.01, "TRANSFER", "Amount exceeds limit"},
		{600, "WITHDRAWAL", "High withdrawal amount"},
	} {
		resp, _ := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{Amount: tc.amount, TransactionType: tc.txType})
		if resp.GetReason() != tc.want {
			t.Errorf("%s %v: reason = %q, want %q", tc.txType, tc.amount, resp.GetReason(), tc.want)
		}
	}
	for _, bad := range []string{"lots", "0", "-5", "NaN"} {
		t.Setenv("FRAUD_MAX_AMOUNT", bad)
		if _, err := LimitsFromEnv(); err == nil {
			t.Errorf("FRAUD_MAX_AMOUNT=%q was accepted", bad)
		}
	}
}

func TestCheckTransactionRecordsMetrics(t *testing.T) {
	metrics.ChecksTotal.Reset()

	c := &Checker{}
	if _, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{
		Amount:          50,
		TransactionType: "DEPOSIT",
	}); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}

	if got := testutil.ToFloat64(metrics.ChecksTotal.WithLabelValues("true", "OK")); got != 1 {
		t.Errorf("fraud_checks_total{approved=true,reason=OK} = %v, want 1", got)
	}
}
