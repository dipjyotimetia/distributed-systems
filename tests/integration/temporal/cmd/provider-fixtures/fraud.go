package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
)

func registerFraudEndpoints(mux *http.ServeMux, evidence *checks) {
	failProviders := false
	// record answers with the vendor's low-risk body, or a bare 503 once /fraud-failure is set.
	record := func(w http.ResponseWriter, provider, identity string, lowRisk any) {
		if identity == "" {
			http.Error(w, "missing fraud identity", http.StatusBadRequest)
			return
		}
		evidence.mu.Lock()
		status := http.StatusOK
		if failProviders {
			status = http.StatusServiceUnavailable
		}
		evidence.ProviderStatuses[provider] = append(evidence.ProviderStatuses[provider], status)
		if provider == "sift" {
			evidence.Fraud[identity]++
		}
		evidence.mu.Unlock()
		if status != http.StatusOK {
			w.WriteHeader(status)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(lowRisk)
	}
	mux.HandleFunc("POST /sift", func(w http.ResponseWriter, r *http.Request) {
		// Transfers carry FRAUD_TRANSFER_MERCHANT_CATEGORY, which the stack sets to 5812 (a
		// high-risk MCC) so fraud-service escalates them to the vendors; the default 4829 is not escalated.
		var body struct {
			APIKey        string `json:"$api_key"`
			Amount        int64  `json:"$amount"`
			UserID        string `json:"$user_id"`
			TransactionID string `json:"$transaction_id"`
			Category      string `json:"$mcc"`
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&body) != nil ||
			body.APIKey == "" || body.UserID == "" || body.Category != "5812" || body.Amount <= 0 {
			http.Error(w, "invalid Sift request", http.StatusBadRequest)
			return
		}
		accountID, _, ok := strings.Cut(body.TransactionID, "-")
		if !ok || accountID == "" {
			http.Error(w, "missing account ID", http.StatusBadRequest)
			return
		}
		record(w, "sift", fmt.Sprintf("%s/%s/TRANSFER/%.2f", body.UserID, accountID, float64(body.Amount)/1e6),
			map[string]any{"status": 0, "score_response": map[string]any{
				"scores": map[string]any{"payment_abuse": map[string]any{"score": 0.1}}}})
	})
	mux.HandleFunc("POST /maxmind", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Event struct {
				TransactionID string `json:"transaction_id"`
			}
		}
		account, license, authed := r.BasicAuth()
		if !authed || account == "" || license == "" ||
			json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&body) != nil {
			http.Error(w, "invalid MaxMind request", http.StatusBadRequest)
			return
		}
		record(w, "maxmind", body.Event.TransactionID, map[string]any{"risk_score": 1})
	})
	mux.HandleFunc("PUT /fraud-failure", func(w http.ResponseWriter, _ *http.Request) {
		evidence.mu.Lock()
		failProviders = true
		evidence.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	})
}
