// Package httpapi serves the customer consent API, the recipient token endpoint
// and the CDR-shaped banking read endpoints.
package httpapi

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/bank"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
)

type Config struct {
	// JWTSecret validates customer JWTs. It is never used to sign: the internal
	// read-only tokens use OPENBANKING_INTERNAL_SECRET.
	JWTSecret []byte
	// TokenSecret signs recipient access tokens. It is separate from JWTSecret so a
	// recipient token can never be accepted as a customer or internal token.
	TokenSecret []byte
	// AdminIDs may register data recipients.
	AdminIDs map[int64]bool
	// PublicURL prefixes pagination links, e.g. https://api.bank.example. When empty
	// the request Host is used.
	PublicURL string
	// TokenTTL is the recipient access token lifetime.
	TokenTTL time.Duration
}

type Server struct {
	Repo   domain.Repository
	Bank   bank.Reader
	Config Config
	// Now is overridable in tests.
	Now func() time.Time
}

var cdsRequests = promauto.NewCounterVec(prometheus.CounterOpts{
	Name: "openbanking_cds_requests_total",
	Help: "CDS data requests by endpoint and audit outcome.",
}, []string{"endpoint", "outcome"})

func (s *Server) now() time.Time {
	if s.Now != nil {
		return s.Now().UTC()
	}
	return time.Now().UTC()
}

func (s *Server) ttl() time.Duration {
	if s.Config.TokenTTL > 0 {
		return s.Config.TokenTTL
	}
	return 5 * time.Minute
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/v1/health", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })

	mux.HandleFunc("POST /api/v1/openbanking/recipients", s.registerRecipient)
	mux.HandleFunc("POST /api/v1/openbanking/consents", s.createConsent)
	mux.HandleFunc("GET /api/v1/openbanking/consents", s.listConsents)
	mux.HandleFunc("POST /api/v1/openbanking/consents/{id}/revoke", s.revokeConsent)
	mux.HandleFunc("GET /api/v1/openbanking/consents/{id}/data-access", s.dataAccess)

	mux.HandleFunc("POST /cds-au/v1/token", s.token)
	mux.HandleFunc("GET /cds-au/v1/banking/accounts", s.cds(domain.ScopeAccountsBasicRead, "accounts", s.listAccounts))
	mux.HandleFunc("GET /cds-au/v1/banking/accounts/{accountId}/transactions", s.cds(domain.ScopeTransactionsRead, "transactions", s.listTransactions))
	return mux
}

type apiError struct {
	Code    string `json:"code"`
	Message string `json:"message,omitempty"`
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(body); err != nil {
		log.Println("openbanking: write response:", err)
	}
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, apiError{Code: code, Message: message})
}

// decode reads a bounded JSON body and rejects unknown fields.
func decode(w http.ResponseWriter, r *http.Request, out any) bool {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	if err := dec.Decode(out); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_INPUT", "malformed request body")
		return false
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		writeError(w, http.StatusBadRequest, "INVALID_INPUT", "unexpected trailing data")
		return false
	}
	return true
}
