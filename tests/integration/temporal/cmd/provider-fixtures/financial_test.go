package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestFinancialFixturesRecordStatusOnlyForWellFormedRequests(t *testing.T) {
	mux := http.NewServeMux()
	registerFinancialEndpoints(mux)
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)

	send := func(method, path, body string, headers map[string]string) int {
		t.Helper()
		request, err := http.NewRequest(method, server.URL+path, strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Content-Type", "application/json")
		for name, value := range headers {
			request.Header.Set(name, value)
		}
		response, err := http.DefaultClient.Do(request)
		if err != nil {
			t.Fatal(err)
		}
		defer response.Body.Close()
		return response.StatusCode
	}
	plaid := map[string]string{"PLAID-CLIENT-ID": "client", "PLAID-SECRET": "secret"}

	if status := send("POST", "/plaid/sandbox/public_token/create", `{"institution_id":"ins"}`, plaid); status != 200 {
		t.Fatalf("token create status=%d", status)
	}
	if status := send("POST", "/plaid/item/public_token/exchange", `{"public_token":"synthetic-public"}`, plaid); status != 200 {
		t.Fatalf("token exchange status=%d", status)
	}
	if status := send("POST", "/plaid/accounts/balance/get", `{"access_token":"synthetic-access"}`, plaid); status != 200 {
		t.Fatalf("balance status=%d", status)
	}
	if status := send("POST", "/plaid/accounts/balance/get", `{"access_token":"other"}`, plaid); status != 400 {
		t.Fatalf("balance with a foreign token status=%d", status)
	}
	if status := send("POST", "/plaid/accounts/balance/get", `{"access_token":"synthetic-access"}`, nil); status != 400 {
		t.Fatalf("balance without credentials status=%d", status)
	}
	if status := send("GET", "/exchange?app_id=x&base=USD", "", nil); status != 200 {
		t.Fatalf("exchange status=%d", status)
	}
	if status := send("GET", "/exchange?base=EUR", "", nil); status != 400 {
		t.Fatalf("exchange with the wrong base status=%d", status)
	}
	if status := send("GET", "/ratings", "", map[string]string{"Authorization": "Bearer key"}); status != 503 {
		t.Fatalf("ratings status=%d", status)
	}
	if status := send("GET", "/ratings", "", nil); status != 400 {
		t.Fatalf("ratings without a key status=%d", status)
	}

	response, err := http.Get(server.URL + "/financial-evidence")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	var attempts map[string][]int
	if err := json.NewDecoder(response.Body).Decode(&attempts); err != nil {
		t.Fatal(err)
	}
	want := map[string][]int{
		"/plaid/sandbox/public_token/create": {200},
		"/plaid/item/public_token/exchange":  {200},
		"/plaid/accounts/balance/get":        {200, 400, 400},
		"/exchange":                          {200, 400},
		"/ratings":                           {503, 400},
	}
	for path, statuses := range want {
		if got := attempts[path]; len(got) != len(statuses) {
			t.Fatalf("%s recorded %v, want %v", path, got, statuses)
		}
		for i, status := range statuses {
			if attempts[path][i] != status {
				t.Fatalf("%s recorded %v, want %v", path, attempts[path], statuses)
			}
		}
	}
}
