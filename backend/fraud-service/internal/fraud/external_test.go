package fraud

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
)

func env(values map[string]string) func(string) string {
	return func(key string) string { return values[key] }
}

func TestVendorsAreOptInOnly(t *testing.T) {
	if got := vendorsFrom(env(nil)); len(got) != 0 {
		t.Fatalf("vendors without configuration: %v", got.Names())
	}
	// A key without an endpoint (or the reverse) does not enable a vendor.
	if got := vendorsFrom(env(map[string]string{"SIFT_API_KEY": "k", "MAXMIND_SCORE_URL": "http://x"})); len(got) != 0 {
		t.Fatalf("partially configured vendors: %v", got.Names())
	}
	// Stripe Radar is never called, whatever is configured.
	got := vendorsFrom(env(map[string]string{
		"STRIPE_API_KEY": "sk", "STRIPE_RADAR_URL": "http://x",
		"SIFT_API_KEY": "k", "SIFT_EVENTS_URL": "http://sift",
		"MAXMIND_ACCOUNT_ID": "1", "MAXMIND_LICENSE_KEY": "l", "MAXMIND_SCORE_URL": "http://mm",
	}))
	if names := got.Names(); len(names) != 2 || names[0] != "sift" || names[1] != "maxmind" {
		t.Fatalf("vendors %v", names)
	}
}

func TestRuleDeclineDoesNotCallVendors(t *testing.T) {
	var calls atomic.Int32
	sift := vendorServer(t, http.StatusOK, `{"status":0,"score_response":{"scores":{"payment_abuse":{"score":0.1}}}}`, &calls)
	c := &Checker{Vendors: vendorsFrom(env(map[string]string{"SIFT_API_KEY": "k", "SIFT_EVENTS_URL": sift.URL}))}
	resp, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{
		Amount: 80, TransactionType: "CARD_PURCHASE", MerchantCategory: "7995",
	})
	if err != nil || resp.GetApproved() || resp.GetReason() != "Gambling merchant" {
		t.Fatalf("approved=%v reason=%q err=%v", resp.GetApproved(), resp.GetReason(), err)
	}
	if calls.Load() != 0 {
		t.Fatalf("vendor calls %d", calls.Load())
	}
}

func TestPaddedMerchantCategoryIsEscalated(t *testing.T) {
	var calls atomic.Int32
	sift := vendorServer(t, http.StatusOK, `{"status":0,"score_response":{"scores":{"payment_abuse":{"score":0.1}}}}`, &calls)
	c := &Checker{Vendors: vendorsFrom(env(map[string]string{"SIFT_API_KEY": "k", "SIFT_EVENTS_URL": sift.URL}))}
	// The rules trim " 5812" to the high-risk restaurants category, so the
	// vendor lookup must use the same trimmed value.
	resp, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{
		Amount: 100, TransactionType: "CARD_PURCHASE", MerchantCategory: " 5812",
	})
	if err != nil || !resp.GetApproved() || resp.GetReason() != "OK" {
		t.Fatalf("approved=%v reason=%q err=%v", resp.GetApproved(), resp.GetReason(), err)
	}
	if calls.Load() != 1 {
		t.Fatalf("vendor calls %d, want 1", calls.Load())
	}
}

func TestUnconfiguredVendorsNeverDecline(t *testing.T) {
	c := &Checker{}
	// 400 on a high-risk MCC scores 0.2 on the rules; 800 scores 0.4 (> 0.3) and used to be declined
	// when the placeholder-key vendors all failed.
	resp, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{Amount: 800, TransactionType: "CARD_PURCHASE", MerchantCategory: "5812"})
	if err != nil || !resp.GetApproved() {
		t.Fatalf("approved=%v reason=%q err=%v", resp.GetApproved(), resp.GetReason(), err)
	}
}

func vendorServer(t *testing.T, status int, body string, calls *atomic.Int32) *httptest.Server {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Method != http.MethodPost {
			t.Errorf("method %s", r.Method)
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(server.Close)
	return server
}

func TestConfiguredVendorScoresAreParsed(t *testing.T) {
	request := &fraudv1.TransactionRequest{Amount: 100, UserId: "7", AccountId: "4", TransactionType: "CARD_PURCHASE", MerchantCategory: "5812"}
	var calls atomic.Int32
	for _, tc := range []struct {
		name, siftBody, maxmindBody string
		approved                    bool
		reason                      string
	}{
		{"low risk", `{"status":0,"score_response":{"scores":{"payment_abuse":{"score":0.12}}}}`, `{"risk_score":3.5}`, true, "OK"},
		{"sift high risk", `{"status":0,"score_response":{"scores":{"payment_abuse":{"score":0.97}}}}`, `{"risk_score":3.5}`, false, "external-high-risk:sift"},
		{"maxmind high risk", `{"status":0,"score_response":{"scores":{"payment_abuse":{"score":0.1}}}}`, `{"risk_score":95}`, false, "external-high-risk:maxmind"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			sift := vendorServer(t, http.StatusOK, tc.siftBody, &calls)
			maxmind := vendorServer(t, http.StatusOK, tc.maxmindBody, &calls)
			c := &Checker{Vendors: vendorsFrom(env(map[string]string{
				"SIFT_API_KEY": "k", "SIFT_EVENTS_URL": sift.URL,
				"MAXMIND_ACCOUNT_ID": "1", "MAXMIND_LICENSE_KEY": "l", "MAXMIND_SCORE_URL": maxmind.URL,
			}))}
			resp, err := c.CheckTransaction(context.Background(), request)
			if err != nil || resp.GetApproved() != tc.approved || resp.GetReason() != tc.reason {
				t.Fatalf("approved=%v reason=%q err=%v", resp.GetApproved(), resp.GetReason(), err)
			}
		})
	}
}

func TestUnparseableVendorAnswerIsAFailure(t *testing.T) {
	var calls atomic.Int32
	sift := vendorServer(t, http.StatusOK, `<html>ok</html>`, &calls)
	result := callSiftScience(context.Background(), sift.URL, "k", &fraudv1.TransactionRequest{})
	if result.OK() {
		t.Fatalf("an unparseable answer counted as a verification: %+v", result)
	}
	maxmind := vendorServer(t, http.StatusOK, `{}`, &calls)
	if result := callMaxMind(context.Background(), maxmind.URL, "1", "l", &fraudv1.TransactionRequest{}); result.OK() {
		t.Fatalf("an answer without a score counted as a verification: %+v", result)
	}
}

func TestAllConfiguredVendorsFailingDeclinesMediumRisk(t *testing.T) {
	var calls atomic.Int32
	down := vendorServer(t, http.StatusServiceUnavailable, `{}`, &calls)
	c := &Checker{Vendors: vendorsFrom(env(map[string]string{"SIFT_API_KEY": "k", "SIFT_EVENTS_URL": down.URL}))}
	resp, err := c.CheckTransaction(context.Background(), &fraudv1.TransactionRequest{Amount: 800, MerchantCategory: "5812"})
	if err != nil || resp.GetApproved() || resp.GetReason() != "external-verification-unavailable" {
		t.Fatalf("approved=%v reason=%q err=%v", resp.GetApproved(), resp.GetReason(), err)
	}
	if calls.Load() != 1 {
		t.Fatalf("vendor calls %d", calls.Load())
	}
}
