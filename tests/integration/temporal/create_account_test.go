package integration

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

// TestCreateAccountAsksForUSD pins the currency the journeys assume: accounts-service
// opens an account without a currency in AUD, while every journey moves USD.
func TestCreateAccountAsksForUSD(t *testing.T) {
	var created map[string]any
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/v1/users/login":
			http.SetCookie(w, &http.Cookie{Name: sessionCookieName, Value: "token", Path: "/", HttpOnly: true})
			fakeReply(w, http.StatusOK, map[string]string{"username": "owner"})
		case r.URL.Path == "/api/v1/accounts" && r.Method == http.MethodPost:
			if err := json.NewDecoder(r.Body).Decode(&created); err != nil {
				t.Errorf("create body: %v", err)
			}
			fakeReply(w, http.StatusCreated, map[string]any{"id": 7, "currency": created["currency"]})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer server.Close()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	id, err := a.CreateAccount(t.Context(), Input{User: "owner"}, "CHECKING", 100)
	if err != nil || id != 7 {
		t.Fatalf("create account: %d, %v", id, err)
	}
	if created["currency"] != "USD" || created["accountType"] != "CHECKING" || created["initialBalance"] != float64(100) {
		t.Fatalf("create request %v", created)
	}
}
