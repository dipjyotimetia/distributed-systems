package httpapi

import (
	"context"
	"net/http"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
)

// contractAPI is the generated OpenAPI server interface
// (contracts/openapi/openbanking.yaml) over the hand-written handlers. The handlers
// authenticate, validate and answer in the shapes the contract documents, so the
// contract declares the version, paging and id parameters as plain strings and the
// generated wrapper never rejects a request before authentication.
type contractAPI struct{ s *Server }

// GetHealth pings the database (2s timeout) when the repository supports it and answers 503 when
// it is unreachable.
func (c contractAPI) GetHealth(w http.ResponseWriter, r *http.Request) {
	if pinger, ok := c.s.Repo.(interface{ Ping(context.Context) error }); ok {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := pinger.Ping(ctx); err != nil {
			http.Error(w, "database unavailable", http.StatusServiceUnavailable)
			return
		}
	}
	w.WriteHeader(http.StatusOK)
}

func (c contractAPI) RegisterRecipient(w http.ResponseWriter, r *http.Request) {
	c.s.registerRecipient(w, r)
}

func (c contractAPI) ListRecipients(w http.ResponseWriter, r *http.Request) {
	c.s.listRecipients(w, r)
}

func (c contractAPI) CreateConsent(w http.ResponseWriter, r *http.Request) {
	c.s.createConsent(w, r)
}

func (c contractAPI) ListConsents(w http.ResponseWriter, r *http.Request) {
	c.s.listConsents(w, r)
}

func (c contractAPI) RevokeConsent(w http.ResponseWriter, r *http.Request, _ ConsentId) {
	c.s.revokeConsent(w, r)
}

func (c contractAPI) AmendConsent(w http.ResponseWriter, r *http.Request, _ string) {
	c.s.amendConsent(w, r)
}

func (c contractAPI) ListDataAccess(w http.ResponseWriter, r *http.Request, _ ConsentId) {
	c.s.dataAccess(w, r)
}

func (c contractAPI) IssueToken(w http.ResponseWriter, r *http.Request) {
	c.s.token(w, r)
}

func (c contractAPI) ListBankingAccounts(w http.ResponseWriter, r *http.Request, _ ListBankingAccountsParams) {
	c.s.cds(domain.ScopeAccountsBasicRead, "accounts", c.s.listAccounts)(w, r)
}

func (c contractAPI) ListBankingBalances(w http.ResponseWriter, r *http.Request, _ ListBankingBalancesParams) {
	c.s.cds(domain.ScopeAccountsBalancesRead, "balances", c.s.listBalances)(w, r)
}

func (c contractAPI) GetBankingAccountBalance(w http.ResponseWriter, r *http.Request, _ string, _ GetBankingAccountBalanceParams) {
	c.s.cds(domain.ScopeAccountsBalancesRead, "balance", c.s.getBalance)(w, r)
}

func (c contractAPI) ListBankingTransactions(w http.ResponseWriter, r *http.Request, _ string, _ ListBankingTransactionsParams) {
	c.s.cds(domain.ScopeTransactionsRead, "transactions", c.s.listTransactions)(w, r)
}

func (c contractAPI) GetBankingTransaction(w http.ResponseWriter, r *http.Request, _, _ string, _ GetBankingTransactionParams) {
	c.s.cds(domain.ScopeTransactionsRead, "transaction", c.s.getTransaction)(w, r)
}

var _ ServerInterface = contractAPI{}

// invalidParameter answers a parameter the generated wrapper could not bind. The
// contract declares every parameter as a string, so this is a defensive fallback.
func invalidParameter(w http.ResponseWriter, _ *http.Request, _ error) {
	writeError(w, http.StatusBadRequest, "INVALID_INPUT", "malformed request parameter")
}
