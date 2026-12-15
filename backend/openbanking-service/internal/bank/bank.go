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
	"math/big"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
)

var ErrUpstream = errors.New("banking service unavailable")

// ErrNotFound is a missing account or transaction at the upstream, not a transport failure.
var ErrNotFound = errors.New("banking resource not found")

type Account struct {
	ID            int64  `json:"id"`
	AccountNumber string `json:"accountNumber"`
	AccountType   string `json:"accountType"`
	Currency      string `json:"currency"`
	Status        string `json:"status"`
	// CreatedAt is accounts-service's local date-time, interpreted as UTC.
	CreatedAt string `json:"createdAt"`
}

// Opened is when the account was created. The zero time means the upstream omitted it.
func (a Account) Opened() time.Time { return parseTime(a.CreatedAt) }

// Transaction is transactions-service's TransactionResponse. Dates are ISO local
// date-times in UTC, and amount is a Java Double, which may be written in
// exponent form (1.0E7), so it is kept as a json.Number and parsed exactly.
type Transaction struct {
	ID            int64       `json:"id"`
	FromAccountID *int64      `json:"fromAccountId"`
	ToAccountID   *int64      `json:"toAccountId"`
	Amount        json.Number `json:"amount"`
	Type          string      `json:"type"`
	Description   string      `json:"description"`
	Status        string      `json:"status"`
	// Cross-currency transfers only. Amount is the debit leg in FxSourceCurrency.
	FxQuoteID         string      `json:"fxQuoteId"`
	FxRate            string      `json:"fxRate"`
	FxSourceCurrency  string      `json:"fxSourceCurrency"`
	FxTargetCurrency  string      `json:"fxTargetCurrency"`
	FxConvertedAmount json.Number `json:"fxConvertedAmount"`
	CreatedAt         string      `json:"createdAt"`
	ProcessedAt       string      `json:"processedAt"`
	// Timestamp is the legacy field name; CreatedAt wins when both are present.
	Timestamp string `json:"timestamp"`
}

func parseTime(value string) time.Time {
	for _, layout := range []string{time.RFC3339Nano, "2006-01-02T15:04:05.999999999"} {
		if parsed, err := time.Parse(layout, value); err == nil {
			return parsed.UTC()
		}
	}
	return time.Time{}
}

// Created is when the transaction was created.
func (t Transaction) Created() time.Time {
	if created := parseTime(t.CreatedAt); !created.IsZero() {
		return created
	}
	return parseTime(t.Timestamp)
}

// Processed is when it was processed, or the creation time when that is unknown.
func (t Transaction) Processed() time.Time {
	if processed := parseTime(t.ProcessedAt); !processed.IsZero() {
		return processed
	}
	return t.Created()
}

// AmountRat returns the exact decimal amount of a transaction.
func (t Transaction) AmountRat() (*big.Rat, error) {
	return t.AmountRatOf(t.Amount)
}

// AmountRatOf parses one decimal field of a transaction.
func (t Transaction) AmountRatOf(amount json.Number) (*big.Rat, error) {
	r, ok := new(big.Rat).SetString(amount.String())
	if !ok {
		return nil, fmt.Errorf("%w: invalid amount %q", ErrUpstream, amount.String())
	}
	return r, nil
}

// TxQuery selects a window of an account's transactions, newest first.
type TxQuery struct {
	AccountID int64
	Oldest    *time.Time
	Newest    *time.Time
	// Offset and Limit are in transactions. Limit may exceed the upstream page
	// size cap; several upstream pages are fetched to fill it.
	Offset, Limit int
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
	// Transaction reads one transaction the customer owns.
	Transaction(ctx context.Context, customerID int64, recipientClientID string, id int64) (Transaction, error)
	// Balance reads the ledger balance of one account the customer owns.
	Balance(ctx context.Context, customerID int64, recipientClientID string, accountID int64) (Balance, error)
}

// Balance is the exact ledger position of an account: posted funds, the amount
// still reserved, and what remains available.
type Balance struct {
	Currency  string
	Posted    string
	Held      string
	Available string
	AsOf      time.Time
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

// upstreamPageSize is the largest page accounts-service and transactions-service accept.
const upstreamPageSize = 100

const maxAccountPages = 20

func (h *HTTP) Accounts(ctx context.Context, customerID int64, clientID string) ([]Account, error) {
	var all []Account
	for p := 0; p < maxAccountPages; p++ {
		var result page[Account]
		query := url.Values{"page": {strconv.Itoa(p)}, "size": {strconv.Itoa(upstreamPageSize)}}
		if err := h.get(ctx, h.AccountsURL+"/api/v1/accounts", query, customerID, clientID, &result); err != nil {
			return nil, err
		}
		all = append(all, result.Content...)
		if result.Last || len(result.Content) == 0 {
			return all, nil
		}
	}
	// Silently dropping accounts would hide data from the recipient.
	return nil, fmt.Errorf("%w: more than %d accounts", ErrUpstream, maxAccountPages*upstreamPageSize)
}

// Transactions returns Limit transactions starting at Offset. The upstream caps
// page size at 100, so a larger CDR page is assembled from consecutive upstream
// pages (at most 11 calls for the CDR maximum of 1000).
func (h *HTTP) Transactions(ctx context.Context, customerID int64, clientID string, q TxQuery) (TxPage, error) {
	base := url.Values{
		"accountId": {strconv.FormatInt(q.AccountID, 10)},
		// No status filter: pending and held movements are part of the CDR feed.
		// Failed and cancelled rows are dropped when the response is mapped,
		// because the CDR status enum is only PENDING and POSTED.
		"size": {strconv.Itoa(upstreamPageSize)},
	}
	const local = "2006-01-02T15:04:05"
	if q.Oldest != nil {
		base.Set("startDate", q.Oldest.UTC().Format(local))
	}
	if q.Newest != nil {
		base.Set("endDate", q.Newest.UTC().Format(local))
	}
	out := TxPage{}
	first, last := q.Offset/upstreamPageSize, (q.Offset+q.Limit-1)/upstreamPageSize
	for p := first; p <= last; p++ {
		query := cloneValues(base)
		query.Set("page", strconv.Itoa(p))
		var result page[Transaction]
		if err := h.get(ctx, h.TransactionsURL+"/api/v1/transactions", query, customerID, clientID, &result); err != nil {
			return TxPage{}, err
		}
		out.TotalElements, out.TotalPages = result.TotalElements, result.TotalPages
		// Take the part of this upstream page inside [Offset, Offset+Limit).
		from := max(q.Offset-p*upstreamPageSize, 0)
		to := min(q.Offset+q.Limit-p*upstreamPageSize, len(result.Content))
		if from < to {
			out.Items = append(out.Items, result.Content[from:to]...)
		}
		if result.Last || len(result.Content) < upstreamPageSize {
			break
		}
	}
	return out, nil
}

// Transaction reads one owned transaction. A missing id is ErrNotFound.
func (h *HTTP) Transaction(ctx context.Context, customerID int64, clientID string, id int64) (Transaction, error) {
	var item Transaction
	path := h.TransactionsURL + "/api/v1/transactions/" + strconv.FormatInt(id, 10)
	if err := h.get(ctx, path, nil, customerID, clientID, &item); err != nil {
		return Transaction{}, err
	}
	if item.ID == 0 {
		return Transaction{}, fmt.Errorf("%w: transaction %d", ErrNotFound, id)
	}
	return item, nil
}

func (h *HTTP) Balance(ctx context.Context, customerID int64, clientID string, accountID int64) (Balance, error) {
	var raw struct {
		Currency         string `json:"currency"`
		PostedBalance    string `json:"postedBalance"`
		HeldAmount       string `json:"heldAmount"`
		AvailableBalance string `json:"availableBalance"`
		AsOf             string `json:"asOf"`
	}
	path := h.AccountsURL + "/api/v2/accounts/" + strconv.FormatInt(accountID, 10) + "/balances"
	if err := h.get(ctx, path, nil, customerID, clientID, &raw); err != nil {
		return Balance{}, err
	}
	posted, err := canonicalDecimal(raw.PostedBalance)
	if err != nil {
		return Balance{}, err
	}
	held, err := canonicalDecimal(raw.HeldAmount)
	if err != nil {
		return Balance{}, err
	}
	available, err := canonicalDecimal(raw.AvailableBalance)
	if err != nil {
		return Balance{}, err
	}
	asOf, err := time.Parse(time.RFC3339Nano, raw.AsOf)
	if err != nil {
		return Balance{}, fmt.Errorf("%w: balance time %q", ErrUpstream, raw.AsOf)
	}
	if strings.TrimSpace(raw.Currency) == "" {
		return Balance{}, fmt.Errorf("%w: balance has no currency", ErrUpstream)
	}
	return Balance{Currency: raw.Currency, Posted: posted, Held: held, Available: available, AsOf: asOf.UTC()}, nil
}

// canonicalDecimal keeps the scale of a plain decimal and rejects anything else.
func canonicalDecimal(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	value, ok := new(big.Rat).SetString(raw)
	if !ok || strings.ContainsAny(raw, "eE+/") {
		return "", fmt.Errorf("%w: invalid amount %q", ErrUpstream, raw)
	}
	scale := 2
	if dot := strings.IndexByte(raw, '.'); dot >= 0 {
		scale = len(raw) - dot - 1
	}
	return value.FloatString(scale), nil
}

func cloneValues(v url.Values) url.Values {
	out := make(url.Values, len(v))
	for k, vals := range v {
		out[k] = append([]string(nil), vals...)
	}
	return out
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
	if resp.StatusCode == http.StatusNotFound {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
		return fmt.Errorf("%w: %s", ErrNotFound, req.URL.Path)
	}
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
		return fmt.Errorf("%w: %s returned %d", ErrUpstream, req.URL.Path, resp.StatusCode)
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8<<20)).Decode(out); err != nil {
		return fmt.Errorf("%w: decode %s: %v", ErrUpstream, req.URL.Path, err)
	}
	return nil
}
