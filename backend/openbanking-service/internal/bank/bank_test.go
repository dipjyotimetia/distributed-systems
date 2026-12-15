package bank

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

var secret = []byte("internal-secret-internal-secret-12345")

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
		if size, _ := strconv.Atoi(r.URL.Query().Get("size")); size > 100 {
			t.Errorf("upstream asked for size %d, but it rejects more than 100", size)
		}
		calls = append(calls, seen{r.URL.Path, r.URL.Query(), claims})
		handler(w, r)
	}))
	t.Cleanup(srv.Close)
	return &HTTP{AccountsURL: srv.URL, TransactionsURL: srv.URL, Secret: secret, Client: srv.Client()}, &calls
}

// accountJSON is AccountResponse as Jackson writes it (every field of the DTO).
func accountJSON(id int, number, kind string) string {
	return fmt.Sprintf(`{"id":%d,"userId":42,"accountNumber":%q,"balance":1500.75,"currency":"AUD","status":"ACTIVE","accountType":%q,"createdAt":"2026-01-02T03:04:05.123456","updatedAt":"2026-01-03T03:04:05"}`, id, number, kind)
}

func TestAccountsPagesThroughAndMintsInternalToken(t *testing.T) {
	h, calls := upstream(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("page") == "0" {
			fmt.Fprintf(w, `{"content":[%s],"last":false,"totalElements":2}`, accountJSON(1, "A1", "CHECKING"))
			return
		}
		fmt.Fprintf(w, `{"content":[%s],"last":true,"totalElements":2}`, accountJSON(2, "A2", "SAVINGS"))
	})
	accounts, err := h.Accounts(context.Background(), 42, "rcp_x")
	if err != nil || len(accounts) != 2 || accounts[1].ID != 2 || accounts[0].Currency != "AUD" || accounts[1].AccountType != "SAVINGS" || accounts[0].Status != "ACTIVE" || !accounts[0].Opened().Equal(time.Date(2026, 1, 2, 3, 4, 5, 123456000, time.UTC)) {
		t.Fatalf("%v %v", accounts, err)
	}
	c := (*calls)[0]
	if c.path != "/api/v1/accounts" || c.claim["userId"].(float64) != 42 || c.claim["act"].(map[string]any)["sub"] != "rcp_x" || c.claim["roles"] != "OPENBANKING_READ" {
		t.Errorf("call %+v", c)
	}
}

func TestAccountsLimitIsAnErrorNotTruncation(t *testing.T) {
	h, _ := upstream(t, func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprintf(w, `{"content":[%s],"last":false}`, accountJSON(1, "A1", "CHECKING"))
	})
	if _, err := h.Accounts(context.Background(), 42, "rcp_x"); !errors.Is(err, ErrUpstream) {
		t.Fatalf("%v", err)
	}
}

// txJSON is TransactionResponse as Jackson writes it (every field of the DTO).
func txJSON(id int) string {
	return fmt.Sprintf(`{"id":%d,"userId":42,"fromAccountId":1,"toAccountId":null,"amount":12.5,"type":"WITHDRAWAL","description":"Rent","status":"COMPLETED","createdAt":"2026-06-01T10:00:00.5","processedAt":"2026-06-01T10:00:01"}`, id)
}

func TestTransactionDTODecoding(t *testing.T) {
	h, calls := upstream(t, func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprintf(w, `{"content":[%s],"totalElements":11,"totalPages":2,"last":true,"first":true}`, txJSON(5))
	})
	oldest := time.Date(2026, 3, 1, 0, 0, 0, 0, time.UTC)
	newest := time.Date(2026, 6, 1, 0, 0, 0, 0, time.FixedZone("x", 3600)) // 2026-05-31T23:00Z
	page, err := h.Transactions(context.Background(), 42, "rcp_x", TxQuery{AccountID: 1, Oldest: &oldest, Newest: &newest, Offset: 0, Limit: 10})
	if err != nil || page.TotalElements != 11 || page.TotalPages != 2 || len(page.Items) != 1 {
		t.Fatalf("%+v %v", page, err)
	}
	tx := page.Items[0]
	if tx.Description != "Rent" || tx.ToAccountID != nil || *tx.FromAccountID != 1 ||
		!tx.Created().Equal(time.Date(2026, 6, 1, 10, 0, 0, 500_000_000, time.UTC)) ||
		!tx.Processed().Equal(time.Date(2026, 6, 1, 10, 0, 1, 0, time.UTC)) {
		t.Errorf("decoded %+v (created %v processed %v)", tx, tx.Created(), tx.Processed())
	}
	q := (*calls)[0].query
	for k, v := range map[string]string{
		"accountId": "1", "page": "0", "size": "100", "startDate": "2026-03-01T00:00:00", "endDate": "2026-05-31T23:00:00",
	} {
		if q.Get(k) != v {
			t.Errorf("query %s = %q, want %q", k, q.Get(k), v)
		}
	}
	if q.Has("status") {
		t.Errorf("status filter %q hides pending movements", q.Get("status"))
	}
}

func TestLegacyTimestampFieldStillDecodes(t *testing.T) {
	tx := Transaction{Timestamp: "2026-06-01T10:00:00"}
	if !tx.Created().Equal(time.Date(2026, 6, 1, 10, 0, 0, 0, time.UTC)) || !tx.Processed().Equal(tx.Created()) {
		t.Errorf("%v %v", tx.Created(), tx.Processed())
	}
	if !(Transaction{}).Created().IsZero() {
		t.Error("missing dates must be zero")
	}
}

func TestAmountIsParsedExactly(t *testing.T) {
	for in, want := range map[string]string{"12.5": "12.50", "1.0E7": "10000000.00", "1E-2": "0.01", "300": "300.00", "0.1": "0.10", "-5.5": "-5.50"} {
		tx := Transaction{Amount: json.Number(in)}
		r, err := tx.AmountRat()
		if err != nil || r.FloatString(2) != want {
			t.Errorf("%s: %v %v", in, r, err)
		}
	}
	if _, err := (Transaction{Amount: json.Number("abc")}).AmountRat(); !errors.Is(err, ErrUpstream) {
		t.Errorf("%v", err)
	}
}

// A CDR page larger than the upstream cap is assembled from several upstream pages.
func TestLargePagesAreFilledFromSeveralUpstreamPages(t *testing.T) {
	const total = 450
	h, calls := upstream(t, func(w http.ResponseWriter, r *http.Request) {
		p, _ := strconv.Atoi(r.URL.Query().Get("page"))
		var items []string
		for i := p * 100; i < min((p+1)*100, total); i++ {
			items = append(items, txJSON(i))
		}
		fmt.Fprintf(w, `{"content":[%s],"totalElements":%d,"totalPages":5,"last":%t}`, strings.Join(items, ","), total, (p+1)*100 >= total)
	})
	page, err := h.Transactions(context.Background(), 42, "rcp_x", TxQuery{AccountID: 1, Offset: 50, Limit: 300})
	if err != nil || len(page.Items) != 300 || page.TotalElements != total {
		t.Fatalf("%d items, %v", len(page.Items), err)
	}
	if page.Items[0].ID != 50 || page.Items[299].ID != 349 {
		t.Errorf("window %d..%d", page.Items[0].ID, page.Items[299].ID)
	}
	if len(*calls) != 4 {
		t.Errorf("%d upstream calls, want 4", len(*calls))
	}
	// The last, partial window stops at the end of the data.
	page, err = h.Transactions(context.Background(), 42, "rcp_x", TxQuery{AccountID: 1, Offset: 400, Limit: 1000})
	if err != nil || len(page.Items) != 50 || page.Items[49].ID != 449 {
		t.Fatalf("%d items, %v", len(page.Items), err)
	}
}

func TestBalanceReadsExactLedgerAmounts(t *testing.T) {
	h, calls := upstream(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v2/accounts/7/balances" {
			t.Errorf("path %s", r.URL.Path)
		}
		_, _ = w.Write([]byte(`{"currency":"AUD","postedBalance":"100.00","heldAmount":"20.00","availableBalance":"80.00","asOf":"2026-11-21T02:00:00Z"}`))
	})
	got, err := h.Balance(context.Background(), 42, "rcp_x", 7)
	if err != nil {
		t.Fatal(err)
	}
	if got.Currency != "AUD" || got.Posted != "100.00" || got.Held != "20.00" || got.Available != "80.00" || !got.AsOf.Equal(time.Date(2026, 11, 21, 2, 0, 0, 0, time.UTC)) {
		t.Fatalf("%+v", got)
	}
	if (*calls)[0].path != "/api/v2/accounts/7/balances" || (*calls)[0].claim["userId"].(float64) != 42 {
		t.Errorf("call %+v", (*calls)[0])
	}
	h, _ = upstream(t, func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"currency":"AUD","postedBalance":"1.0E2","heldAmount":"0.00","availableBalance":"100.00","asOf":"2026-11-21T02:00:00Z"}`))
	})
	if _, err := h.Balance(context.Background(), 42, "rcp_x", 7); !errors.Is(err, ErrUpstream) {
		t.Fatalf("exponent amount: %v", err)
	}
}

func TestUpstreamFailures(t *testing.T) {
	for name, handler := range map[string]http.HandlerFunc{
		"404":      func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(404) },
		"500":      func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(500) },
		"bad json": func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("<html>")) },
	} {
		h, _ := upstream(t, handler)
		want := ErrUpstream
		if name == "404" {
			want = ErrNotFound
		}
		if _, err := h.Accounts(context.Background(), 1, "x"); !errors.Is(err, want) {
			t.Errorf("%s accounts: %v", name, err)
		}
		if _, err := h.Transactions(context.Background(), 1, "x", TxQuery{AccountID: 1, Limit: 1}); !errors.Is(err, want) {
			t.Errorf("%s transactions: %v", name, err)
		}
		if _, err := h.Transaction(context.Background(), 1, "x", 1); !errors.Is(err, want) {
			t.Errorf("%s transaction: %v", name, err)
		}
		if _, err := h.Balance(context.Background(), 1, "x", 1); !errors.Is(err, want) {
			t.Errorf("%s balance: %v", name, err)
		}
	}
	h := &HTTP{AccountsURL: "http://127.0.0.1:1", Secret: secret}
	if _, err := h.Accounts(context.Background(), 1, "x"); !errors.Is(err, ErrUpstream) {
		t.Errorf("connection refused: %v", err)
	}
}
