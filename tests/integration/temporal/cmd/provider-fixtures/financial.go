package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
)

func registerFinancialEndpoints(mux *http.ServeMux) {
	var mu sync.Mutex
	attempts := make(map[string][]int)
	// A fixture records its configured status only for a well-formed request, so
	// the recorded 200 or 503 shows the accounts service sent the expected call.
	// Any other request is recorded and answered as 400.
	fixture := func(method, path, response string, status int, valid func(*http.Request, map[string]any) bool) {
		mux.HandleFunc(method+" "+path, func(w http.ResponseWriter, r *http.Request) {
			var body map[string]any
			if method == "POST" {
				if json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&body) != nil || len(body) == 0 {
					http.Error(w, "missing JSON payload", http.StatusBadRequest)
					return
				}
			}
			if !valid(r, body) {
				mu.Lock()
				attempts[path] = append(attempts[path], http.StatusBadRequest)
				mu.Unlock()
				http.Error(w, "unexpected request shape", http.StatusBadRequest)
				return
			}
			mu.Lock()
			attempts[path] = append(attempts[path], status)
			mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(status)
			fmt.Fprint(w, response)
		})
	}
	plaidAuth := func(r *http.Request) bool {
		return r.Header.Get("PLAID-CLIENT-ID") != "" && r.Header.Get("PLAID-SECRET") != ""
	}
	fixture("POST", "/plaid/sandbox/public_token/create", `{"public_token":"synthetic-public"}`, 200,
		func(r *http.Request, body map[string]any) bool { return plaidAuth(r) && body["institution_id"] != nil })
	fixture("POST", "/plaid/item/public_token/exchange", `{"access_token":"synthetic-access"}`, 200,
		func(r *http.Request, body map[string]any) bool {
			return plaidAuth(r) && body["public_token"] == "synthetic-public"
		})
	fixture("POST", "/plaid/accounts/balance/get", `{"accounts":[]}`, 200,
		func(r *http.Request, body map[string]any) bool {
			return plaidAuth(r) && body["access_token"] == "synthetic-access"
		})
	fixture("GET", "/exchange", `{"base":"USD","rates":{"USD":1}}`, 200,
		func(r *http.Request, _ map[string]any) bool {
			return r.URL.Query().Get("base") == "USD" && r.URL.Query().Get("app_id") != ""
		})
	fixture("GET", "/ratings", `{"error":"unavailable"}`, 503,
		func(r *http.Request, _ map[string]any) bool {
			token, found := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
			return found && token != ""
		})
	mux.HandleFunc("GET /financial-evidence", func(w http.ResponseWriter, _ *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(attempts)
	})

	objects := make(map[string][]byte)
	mux.HandleFunc("PUT /statements-test/{key...}", func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 32768))
		if err != nil || !json.Valid(body) || r.Header.Get("Content-Type") != "application/json" {
			http.Error(w, "invalid object", http.StatusBadRequest)
			return
		}
		key := r.PathValue("key")
		mu.Lock()
		defer mu.Unlock()
		if _, exists := objects[key]; exists {
			http.Error(w, "duplicate object", http.StatusConflict)
			return
		}
		objects[key] = body
		w.WriteHeader(http.StatusOK)
	})
	mux.HandleFunc("GET /statements-test/{key...}", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		data, ok := objects[r.PathValue("key")]
		if !ok {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(data)
	})
}
