package bank

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

var secret = []byte("jwt-secret-jwt-secret-jwt-secret-12")

type seen struct {
	path  string
	query url.Values
	claim jwt.MapClaims
}

func upstream(t *testing.T, handler func(w http.ResponseWriter, r *http.Request)) (*HTTP, *[]seen) {
	t.Helper()
	var calls []seen
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var claims jwt.MapClaims
		raw := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		if _, err := jwt.ParseWithClaims(raw, &claims, func(*jwt.Token) (any, error) { return secret, nil }, jwt.WithValidMethods([]string{"HS256"})); err != nil {
			t.Errorf("upstream got an invalid token: %v", err)
		}
		if r.Method != http.MethodGet {
			t.Errorf("non-GET %s sent upstream", r.Method)
		}
		calls = append(calls, seen{r.URL.Path, r.URL.Query(), claims})
		handler(w, r)
	}))
	t.Cleanup(srv.Close)
	return &HTTP{AccountsURL: srv.URL, TransactionsURL: srv.URL, Secret: secret, Client: srv.Client()}, &calls
}

func TestAccountsPagesThroughAndMintsCustomerToken(t *testing.T) {
	h, calls := upstream(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("page") == "0" {
			_, _ = w.Write([]byte(`{"content":[{"id":1,"accountNumber":"A1","accountType":"CHECKING","currency":"AUD","status":"ACTIVE"}],"last":false}`))
			return
		}
		_, _ = w.Write([]byte(`{"content":[{"id":2,"accountNumber":"A2","accountType":"SAVINGS","currency":"AUD","status":"ACTIVE"}],"last":true}`))
	})
	accounts, err := h.Accounts(context.Background(), 42, "rcp_x")
	if err != nil || len(accounts) != 2 || accounts[1].ID != 2 {
		t.Fatalf("%v %v", accounts, err)
	}
	if len(*calls) != 2 {
		t.Fatalf("%d calls", len(*calls))
	}
	c := (*calls)[0]
	if c.path != "/api/v1/accounts" || c.claim["userId"].(float64) != 42 || c.claim["act"].(map[string]any)["sub"] != "rcp_x" || c.claim["roles"] != "OPENBANKING_READ" {
		t.Errorf("call %+v", c)
	}
}

func TestTransactionsQuery(t *testing.T) {
	h, calls := upstream(t, func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"content":[{"id":5,"fromAccountId":1,"toAccountId":null,"amount":12.50,"type":"WITHDRAWAL","status":"COMPLETED","timestamp":"2026-06-01T10:00:00.5"}],"totalElements":11,"totalPages":2,"last":false}`))
	})
	oldest := time.Date(2026, 3, 1, 0, 0, 0, 0, time.UTC)
	newest := time.Date(2026, 6, 1, 0, 0, 0, 0, time.FixedZone("x", 3600)) // 2026-05-31T23:00Z
	page, err := h.Transactions(context.Background(), 42, "rcp_x", TxQuery{AccountID: 1, Oldest: &oldest, Newest: &newest, Page: 1, Size: 10})
	if err != nil || page.TotalElements != 11 || page.TotalPages != 2 || len(page.Items) != 1 {
		t.Fatalf("%+v %v", page, err)
	}
	tx := page.Items[0]
	if tx.Amount.String() != "12.50" || tx.ToAccountID != nil || *tx.FromAccountID != 1 || !tx.Time().Equal(time.Date(2026, 6, 1, 10, 0, 0, 500_000_000, time.UTC)) {
		t.Errorf("decoded %+v (%v)", tx, tx.Time())
	}
	q := (*calls)[0].query
	for k, v := range map[string]string{
		"accountId": "1", "status": "COMPLETED", "page": "1", "size": "10", "startDate": "2026-03-01T00:00:00", "endDate": "2026-05-31T23:00:00",
	} {
		if q.Get(k) != v {
			t.Errorf("query %s = %q, want %q", k, q.Get(k), v)
		}
	}
}

func TestUpstreamFailures(t *testing.T) {
	for name, handler := range map[string]http.HandlerFunc{
		"404":      func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(404) },
		"500":      func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(500) },
		"bad json": func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("<html>")) },
	} {
		h, _ := upstream(t, handler)
		if _, err := h.Accounts(context.Background(), 1, "x"); !errors.Is(err, ErrUpstream) {
			t.Errorf("%s: %v", name, err)
		}
		if _, err := h.Transactions(context.Background(), 1, "x", TxQuery{AccountID: 1, Size: 1}); !errors.Is(err, ErrUpstream) {
			t.Errorf("%s: %v", name, err)
		}
	}
	h := &HTTP{AccountsURL: "http://127.0.0.1:1", Secret: secret}
	if _, err := h.Accounts(context.Background(), 1, "x"); !errors.Is(err, ErrUpstream) {
		t.Errorf("connection refused: %v", err)
	}
}
