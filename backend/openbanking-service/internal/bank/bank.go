// Package bank reads account and transaction data from accounts-service and
// transactions-service over their public HTTP APIs, as the consenting customer.
// There is no ledger or transactions gRPC method that lists accounts or
// transactions (GetAccount and GetTransaction return identity fields only), and
// this service must not read other services' database schemas.
package bank

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
)

var ErrUpstream = errors.New("banking service unavailable")

type Account struct {
	ID            int64  `json:"id"`
	AccountNumber string `json:"accountNumber"`
	AccountType   string `json:"accountType"`
	Currency      string `json:"currency"`
	Status        string `json:"status"`
}

type Transaction struct {
	ID            int64       `json:"id"`
	FromAccountID *int64      `json:"fromAccountId"`
	ToAccountID   *int64      `json:"toAccountId"`
	Amount        json.Number `json:"amount"`
	Type          string      `json:"type"`
	Status        string      `json:"status"`
	Timestamp     string      `json:"timestamp"`
}

// Time parses the upstream timestamp, which is an ISO local date-time in UTC.
func (t Transaction) Time() time.Time {
	for _, layout := range []string{time.RFC3339Nano, "2006-01-02T15:04:05.999999999"} {
		if parsed, err := time.Parse(layout, t.Timestamp); err == nil {
			return parsed.UTC()
		}
	}
	return time.Time{}
}

type TxQuery struct {
	AccountID int64
	Oldest    *time.Time
	Newest    *time.Time
	// Page is zero-based, Size is the page size.
	Page, Size int
}

type TxPage struct {
	Items         []Transaction
	TotalElements int
	TotalPages    int
}

// Reader is the read-only view of the bank used by the CDS handlers.
type Reader interface {
	// Accounts lists every account owned by the customer.
	Accounts(ctx context.Context, customerID int64, recipientClientID string) ([]Account, error)
	// Transactions lists the completed transactions touching one account.
	Transactions(ctx context.Context, customerID int64, recipientClientID string, q TxQuery) (TxPage, error)
}

// HTTP implements Reader. Each call mints a fresh one-minute internal JWT for the
// consenting customer.
type HTTP struct {
	AccountsURL     string
	TransactionsURL string
	Secret          []byte
	Client          *http.Client
	Now             func() time.Time
}

type page[T any] struct {
	Content       []T  `json:"content"`
	Last          bool `json:"last"`
	TotalElements int  `json:"totalElements"`
	TotalPages    int  `json:"totalPages"`
}

const maxAccountPages = 20

func (h *HTTP) Accounts(ctx context.Context, customerID int64, clientID string) ([]Account, error) {
	var all []Account
	for p := 0; p < maxAccountPages; p++ {
		var result page[Account]
		query := url.Values{"page": {strconv.Itoa(p)}, "size": {"100"}}
		if err := h.get(ctx, h.AccountsURL+"/api/v1/accounts", query, customerID, clientID, &result); err != nil {
			return nil, err
		}
		all = append(all, result.Content...)
		if result.Last || len(result.Content) == 0 {
			return all, nil
		}
	}
	return all, nil
}

func (h *HTTP) Transactions(ctx context.Context, customerID int64, clientID string, q TxQuery) (TxPage, error) {
	query := url.Values{
		"accountId": {strconv.FormatInt(q.AccountID, 10)},
		// Only settled movements are shared; the CDR has no FAILED status.
		"status": {"COMPLETED"},
		"page":   {strconv.Itoa(q.Page)},
		"size":   {strconv.Itoa(q.Size)},
	}
	const local = "2006-01-02T15:04:05"
	if q.Oldest != nil {
		query.Set("startDate", q.Oldest.UTC().Format(local))
	}
	if q.Newest != nil {
		query.Set("endDate", q.Newest.UTC().Format(local))
	}
	var result page[Transaction]
	if err := h.get(ctx, h.TransactionsURL+"/api/v1/transactions", query, customerID, clientID, &result); err != nil {
		return TxPage{}, err
	}
	return TxPage{Items: result.Content, TotalElements: result.TotalElements, TotalPages: result.TotalPages}, nil
}

func (h *HTTP) get(ctx context.Context, endpoint string, query url.Values, customerID int64, clientID string, out any) error {
	now := time.Now
	if h.Now != nil {
		now = h.Now
	}
	token, err := auth.MintInternal(h.Secret, customerID, clientID, now())
	if err != nil {
		return fmt.Errorf("%w: %v", ErrUpstream, err)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint+"?"+query.Encode(), nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Accept", "application/json")
	client := h.Client
	if client == nil {
		client = &http.Client{Timeout: 10 * time.Second}
	}
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrUpstream, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
		return fmt.Errorf("%w: %s returned %d", ErrUpstream, req.URL.Path, resp.StatusCode)
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8<<20)).Decode(out); err != nil {
		return fmt.Errorf("%w: decode %s: %v", ErrUpstream, req.URL.Path, err)
	}
	return nil
}
