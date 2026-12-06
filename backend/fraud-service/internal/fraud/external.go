package fraud

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/fraud-service/internal/metrics"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

// Vendor integrations are optional. A vendor is called only when both its credentials and its
// endpoint URL are configured; there are no placeholder keys or default endpoints. Without any
// configured vendor the checker scores on its rules alone.
//
//	Sift:    SIFT_API_KEY + SIFT_EVENTS_URL (e.g. https://api.sift.com/v205/events)
//	MaxMind: MAXMIND_ACCOUNT_ID + MAXMIND_LICENSE_KEY + MAXMIND_SCORE_URL
//	         (e.g. https://minfraud.maxmind.com/minfraud/v2.0/score)
//
// A check never changes vendor state: nothing is added to vendor block or value lists.

// externalClient injects traceparent and records a client span for each vendor call.
var externalClient = &http.Client{Timeout: 5 * time.Second, Transport: otelhttp.NewTransport(http.DefaultTransport)}

// maxVendorBody bounds how much of a vendor response is read.
const maxVendorBody = 1 << 20

// vendorDeclineScore is the normalised (0..1) vendor risk at or above which a request is declined.
const vendorDeclineScore = 0.9

type ExternalResult struct {
	Provider string
	Status   int
	// Score is the vendor's risk, normalised to 0..1. It is meaningful only when OK() is true.
	Score float64
	Err   error
}

func (r ExternalResult) OK() bool {
	return r.Err == nil && r.Status >= 200 && r.Status < 300
}

// vendor is one configured external risk provider.
type vendor struct {
	name  string
	check func(context.Context, *fraudv1.TransactionRequest) ExternalResult
}

// Vendors holds the configured vendors. It is read from the environment once.
type Vendors []vendor

// VendorsFromEnv returns the vendors whose credentials and endpoint are all configured.
func VendorsFromEnv() Vendors {
	return vendorsFrom(os.Getenv)
}

func vendorsFrom(getenv func(string) string) Vendors {
	var vendors Vendors
	if key, endpoint := getenv("SIFT_API_KEY"), getenv("SIFT_EVENTS_URL"); key != "" && endpoint != "" {
		vendors = append(vendors, vendor{name: "sift", check: func(ctx context.Context, req *fraudv1.TransactionRequest) ExternalResult {
			return callSiftScience(ctx, endpoint, key, req)
		}})
	}
	if account, license, endpoint := getenv("MAXMIND_ACCOUNT_ID"), getenv("MAXMIND_LICENSE_KEY"), getenv("MAXMIND_SCORE_URL"); account != "" && license != "" && endpoint != "" {
		vendors = append(vendors, vendor{name: "maxmind", check: func(ctx context.Context, req *fraudv1.TransactionRequest) ExternalResult {
			return callMaxMind(ctx, endpoint, account, license, req)
		}})
	}
	return vendors
}

// Names lists the configured vendors (for the startup log).
func (v Vendors) Names() []string {
	names := make([]string, 0, len(v))
	for _, vendor := range v {
		names = append(names, vendor.name)
	}
	return names
}

func (v Vendors) fanOut(ctx context.Context, req *fraudv1.TransactionRequest) []ExternalResult {
	if len(v) == 0 {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()

	results := make([]ExternalResult, len(v))
	var wg sync.WaitGroup
	for i, vendor := range v {
		wg.Add(1)
		go func() {
			defer wg.Done()
			results[i] = vendor.check(ctx, req)
		}()
	}
	wg.Wait()
	return results
}

// post sends a JSON body and decodes a JSON answer into out. A non-2xx status is returned without
// decoding; an undecodable 2xx answer is an error.
func post(ctx context.Context, provider, endpoint string, body any, out any, prepare func(*http.Request)) ExternalResult {
	payload, err := json.Marshal(body)
	if err != nil {
		return ExternalResult{Provider: provider, Err: err}
	}
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
	if err != nil {
		log.Printf("%s: build request: %v", provider, err)
		return ExternalResult{Provider: provider, Err: err}
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("Accept", "application/json")
	if prepare != nil {
		prepare(httpReq)
	}
	start := time.Now()
	resp, err := externalClient.Do(httpReq)
	dur := time.Since(start)
	if err != nil {
		log.Printf("%s: %v", provider, err)
		metrics.ObserveExternal(provider, 0, dur)
		return ExternalResult{Provider: provider, Err: err}
	}
	defer resp.Body.Close()
	metrics.ObserveExternal(provider, resp.StatusCode, dur)
	result := ExternalResult{Provider: provider, Status: resp.StatusCode}
	if !result.OK() {
		log.Printf("%s: status %d", provider, resp.StatusCode)
		return result
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, maxVendorBody)).Decode(out); err != nil {
		result.Err = fmt.Errorf("%s: decode response: %w", provider, err)
		log.Print(result.Err)
	}
	return result
}

func callSiftScience(ctx context.Context, endpoint, apiKey string, req *fraudv1.TransactionRequest) ExternalResult {
	body := map[string]any{
		"$api_key":        apiKey,
		"$type":           "$transaction",
		"$amount":         int64(req.GetAmount() * 1e6),
		"$user_id":        req.GetUserId(),
		"$currency_code":  "USD",
		"$transaction_id": fmt.Sprintf("%s-%d", req.GetAccountId(), time.Now().UnixMilli()),
		"$mcc":            req.GetMerchantCategory(),
	}
	var answer struct {
		Status        *int `json:"status"`
		ScoreResponse struct {
			Scores struct {
				PaymentAbuse struct {
					Score *float64 `json:"score"`
				} `json:"payment_abuse"`
			} `json:"scores"`
		} `json:"score_response"`
	}
	result := post(ctx, "sift", withQuery(endpoint, "return_score=true"), body, &answer, nil)
	if !result.OK() {
		return result
	}
	score := answer.ScoreResponse.Scores.PaymentAbuse.Score
	if answer.Status == nil || *answer.Status != 0 || score == nil || *score < 0 || *score > 1 {
		result.Err = fmt.Errorf("sift: response without a payment abuse score")
		return result
	}
	result.Score = *score
	return result
}

func callMaxMind(ctx context.Context, endpoint, accountID, licenseKey string, req *fraudv1.TransactionRequest) ExternalResult {
	body := map[string]any{
		"event": map[string]string{
			"transaction_id": fmt.Sprintf("%s-%d", req.GetAccountId(), time.Now().UnixMilli()),
			"type":           "purchase",
		},
		"account": map[string]string{"user_id": req.GetUserId()},
		"order":   map[string]any{"amount": req.GetAmount()},
	}
	var answer struct {
		RiskScore *float64 `json:"risk_score"`
	}
	result := post(ctx, "maxmind", endpoint, body, &answer, func(r *http.Request) { r.SetBasicAuth(accountID, licenseKey) })
	if !result.OK() {
		return result
	}
	// minFraud risk_score is a percentage (0.01..99).
	if answer.RiskScore == nil || *answer.RiskScore < 0 || *answer.RiskScore > 100 {
		result.Err = fmt.Errorf("maxmind: response without a risk score")
		return result
	}
	result.Score = *answer.RiskScore / 100
	return result
}

func withQuery(endpoint, query string) string {
	if strings.Contains(endpoint, "?") {
		return endpoint + "&" + query
	}
	return endpoint + "?" + query
}
