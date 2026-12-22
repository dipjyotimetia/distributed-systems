package httpapi

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"log"
	"net/http"
	"slices"
	"strings"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/bank"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/google/uuid"
)

func (s *Server) customer(w http.ResponseWriter, r *http.Request) (int64, bool) {
	id, err := auth.Customer(r, s.Config.JWTSecret)
	if err != nil {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "sign in to continue")
		return 0, false
	}
	return id, true
}

type registerRecipientRequest struct {
	Name        string `json:"name"`
	MTLSSubject string `json:"mtlsSubject"`
	// MTLSCertificateSHA256 pins the client certificate: the hex SHA-256 of its DER
	// encoding. Required with mtlsSubject.
	MTLSCertificateSHA256 string `json:"mtlsCertificateSha256"`
}

type registerRecipientResponse struct {
	ID       string `json:"id"`
	ClientID string `json:"clientId"`
	Name     string `json:"name"`
	// ClientSecret is returned once. It is empty for an mTLS-only recipient.
	ClientSecret string `json:"clientSecret,omitempty"`
	MTLSSubject  string `json:"mtlsSubject,omitempty"`
}

// registerRecipient lets a configured administrator register a data recipient.
func (s *Server) registerRecipient(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	if !s.Config.AdminIDs[userID] {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "recipient registration is restricted")
		return
	}
	var req registerRecipientRequest
	if !decode(w, r, &req) {
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" || len(name) > 120 {
		writeError(w, http.StatusBadRequest, "INVALID_INPUT", "name is required (max 120 characters)")
		return
	}
	subject := strings.TrimSpace(req.MTLSSubject)
	var thumbprint string
	if (subject == "") != (strings.TrimSpace(req.MTLSCertificateSHA256) == "") {
		writeError(w, http.StatusBadRequest, "INVALID_INPUT", "mtlsSubject and mtlsCertificateSha256 go together")
		return
	}
	if subject != "" {
		sum, err := hex.DecodeString(strings.TrimSpace(req.MTLSCertificateSHA256))
		if err != nil || len(sum) != sha256.Size {
			writeError(w, http.StatusBadRequest, "INVALID_INPUT", "mtlsCertificateSha256 must be 64 hex characters")
			return
		}
		thumbprint = base64.RawURLEncoding.EncodeToString(sum)
	}
	rec := domain.Recipient{
		ID:          uuid.NewString(),
		ClientID:    "rcp_" + strings.ReplaceAll(uuid.NewString(), "-", ""),
		Name:        name,
		MTLSSubject: subject, MTLSThumbprint: thumbprint,
		Active:    true,
		CreatedAt: s.now(),
	}
	resp := registerRecipientResponse{ID: rec.ID, ClientID: rec.ClientID, Name: rec.Name, MTLSSubject: rec.MTLSSubject}
	if rec.MTLSSubject == "" {
		secret, hash, err := auth.NewSecret()
		if err != nil {
			writeError(w, http.StatusInternalServerError, "INTERNAL", "could not register recipient")
			return
		}
		rec.SecretHash, resp.ClientSecret = hash, secret
	}
	if _, err := s.Repo.CreateRecipient(r.Context(), rec); err != nil {
		if errors.Is(err, domain.ErrDuplicate) {
			writeError(w, http.StatusConflict, "CONFLICT", "mtlsSubject is already registered")
			return
		}
		log.Println("openbanking: create recipient:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not register recipient")
		return
	}
	writeJSON(w, http.StatusCreated, resp)
}

// listRecipients names the recipients a customer can share data with. Credentials and
// certificate details stay out of the answer.
func (s *Server) listRecipients(w http.ResponseWriter, r *http.Request) {
	if _, ok := s.customer(w, r); !ok {
		return
	}
	active, err := s.Repo.ActiveRecipients(r.Context())
	if err != nil {
		log.Println("openbanking: list recipients:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not list recipients")
		return
	}
	items := make([]recipientView, 0, len(active))
	for _, rec := range active {
		items = append(items, recipientView{ClientID: rec.ClientID, Name: rec.Name})
	}
	writeJSON(w, http.StatusOK, map[string]any{"recipients": items})
}

type createConsentRequest struct {
	RecipientClientID string   `json:"recipientClientId"`
	Scopes            []string `json:"scopes"`
	AccountIDs        []int64  `json:"accountIds"`
	// SharingDuration is in seconds, as in the CDR, and at most 365 days.
	SharingDuration int64 `json:"sharingDuration"`
}

type recipientView struct {
	ClientID string `json:"clientId"`
	Name     string `json:"name"`
}

type consentView struct {
	ID         string        `json:"id"`
	Recipient  recipientView `json:"recipient"`
	Scopes     []string      `json:"scopes"`
	AccountIDs []int64       `json:"accountIds"`
	Status     string        `json:"status"`
	CreatedAt  time.Time     `json:"createdAt"`
	ExpiresAt  time.Time     `json:"expiresAt"`
	RevokedAt  *time.Time    `json:"revokedAt,omitempty"`
}

func (s *Server) view(c domain.Consent, rec domain.Recipient) consentView {
	return consentView{
		ID: c.ID, Recipient: recipientView{ClientID: rec.ClientID, Name: rec.Name},
		Scopes: c.Scopes, AccountIDs: c.AccountIDs, Status: c.EffectiveStatus(s.now()),
		CreatedAt: c.CreatedAt, ExpiresAt: c.ExpiresAt, RevokedAt: c.RevokedAt,
	}
}

func (s *Server) createConsent(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	var req createConsentRequest
	if !decode(w, r, &req) {
		return
	}
	now := s.now()
	if req.SharingDuration > int64(domain.MaxSharingDuration/time.Second) {
		writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", "sharing duration must be at most 365 days")
		return
	}
	scopes, accounts, expires, err := domain.NewConsent(req.Scopes, req.AccountIDs, time.Duration(req.SharingDuration)*time.Second, now)
	if err != nil {
		writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", err.Error())
		return
	}
	rec, err := s.Repo.RecipientByClientID(r.Context(), req.RecipientClientID)
	if errors.Is(err, domain.ErrNotFound) || (err == nil && !rec.Active) {
		writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", "unknown data recipient")
		return
	}
	if err != nil {
		log.Println("openbanking: recipient lookup:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not create consent")
		return
	}
	// Ownership is checked by asking the accounts API as this customer, never by
	// reading the accounts schema.
	bankCtx, cancel := context.WithTimeout(r.Context(), upstreamTimeout)
	defer cancel()
	owned, err := s.Bank.Accounts(bankCtx, userID, rec.ClientID)
	if err != nil {
		log.Println("openbanking: list accounts:", err)
		writeError(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "accounts are temporarily unavailable")
		return
	}
	for _, id := range accounts {
		if !slices.ContainsFunc(owned, func(a bank.Account) bool { return a.ID == id }) {
			writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", "an account does not exist or is not yours")
			return
		}
	}
	consent, err := s.Repo.CreateConsent(r.Context(), domain.Consent{
		ID: uuid.NewString(), CustomerID: userID, RecipientID: rec.ID, Scopes: scopes, AccountIDs: accounts,
		Status: domain.StatusActive, CreatedAt: now, ExpiresAt: expires,
	})
	if err != nil {
		log.Println("openbanking: create consent:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not create consent")
		return
	}
	writeJSON(w, http.StatusCreated, s.view(consent, rec))
}

func (s *Server) listConsents(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	consents, err := s.Repo.ConsentsByCustomer(r.Context(), userID)
	if err != nil {
		log.Println("openbanking: list consents:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not list consents")
		return
	}
	recipients := map[string]domain.Recipient{}
	items := make([]consentView, 0, len(consents))
	for _, c := range consents {
		rec, seen := recipients[c.RecipientID]
		if !seen {
			if rec, err = s.Repo.RecipientByID(r.Context(), c.RecipientID); err != nil {
				log.Println("openbanking: recipient lookup:", err)
				writeError(w, http.StatusInternalServerError, "INTERNAL", "could not list consents")
				return
			}
			recipients[c.RecipientID] = rec
		}
		items = append(items, s.view(c, rec))
	}
	writeJSON(w, http.StatusOK, map[string]any{"consents": items})
}

type amendConsentRequest struct {
	Scopes          *[]string `json:"scopes"`
	AccountIDs      *[]int64  `json:"accountIds"`
	SharingDuration *int64    `json:"sharingDuration"`
}

// amendConsent narrows or replaces the grant. The sharing period cannot be extended.
func (s *Server) amendConsent(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	var req amendConsentRequest
	if !decode(w, r, &req) {
		return
	}
	if req.Scopes == nil && req.AccountIDs == nil && req.SharingDuration == nil {
		writeError(w, http.StatusBadRequest, "INVALID_INPUT", "nothing to amend")
		return
	}
	current, err := s.Repo.Consent(r.Context(), r.PathValue("id"))
	if errors.Is(err, domain.ErrNotFound) || (err == nil && current.CustomerID != userID) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "consent not found")
		return
	}
	if err != nil {
		log.Println("openbanking: read consent:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not amend consent")
		return
	}
	var duration *time.Duration
	if req.SharingDuration != nil {
		d := time.Duration(*req.SharingDuration) * time.Second
		duration = &d
	}
	var scopes []string
	var accounts []int64
	if req.Scopes != nil {
		scopes = *req.Scopes
	}
	if req.AccountIDs != nil {
		accounts = *req.AccountIDs
	}
	next, err := domain.Amend(current, scopes, accounts, duration, s.now())
	if errors.Is(err, domain.ErrInactive) {
		writeError(w, http.StatusConflict, "CONSENT_NOT_ACTIVE", "consent is not active")
		return
	}
	if err != nil {
		writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", err.Error())
		return
	}
	if req.AccountIDs != nil {
		rec, recErr := s.Repo.RecipientByID(r.Context(), current.RecipientID)
		if recErr != nil {
			log.Println("openbanking: recipient lookup:", recErr)
			writeError(w, http.StatusInternalServerError, "INTERNAL", "could not amend consent")
			return
		}
		bankCtx, cancel := context.WithTimeout(r.Context(), upstreamTimeout)
		defer cancel()
		owned, bankErr := s.Bank.Accounts(bankCtx, userID, rec.ClientID)
		if bankErr != nil {
			log.Println("openbanking: list accounts:", bankErr)
			writeError(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "accounts are temporarily unavailable")
			return
		}
		for _, id := range next.AccountIDs {
			if !slices.ContainsFunc(owned, func(a bank.Account) bool { return a.ID == id }) {
				writeError(w, http.StatusUnprocessableEntity, "INVALID_INPUT", "an account does not exist or is not yours")
				return
			}
		}
	}
	updated, err := s.Repo.UpdateConsent(r.Context(), next, s.now())
	if errors.Is(err, domain.ErrNotFound) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "consent not found")
		return
	}
	if errors.Is(err, domain.ErrInactive) {
		writeError(w, http.StatusConflict, "CONSENT_NOT_ACTIVE", "consent is not active")
		return
	}
	if err != nil {
		log.Println("openbanking: amend consent:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not amend consent")
		return
	}
	rec, err := s.Repo.RecipientByID(r.Context(), updated.RecipientID)
	if err != nil {
		log.Println("openbanking: recipient lookup:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not amend consent")
		return
	}
	writeJSON(w, http.StatusOK, s.view(updated, rec))
}

// revokeConsent takes effect immediately: every CDS call reads the stored status.
func (s *Server) revokeConsent(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	consent, err := s.Repo.RevokeConsent(r.Context(), userID, r.PathValue("id"), s.now())
	if errors.Is(err, domain.ErrNotFound) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "consent not found")
		return
	}
	if err != nil {
		log.Println("openbanking: revoke consent:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not revoke consent")
		return
	}
	rec, err := s.Repo.RecipientByID(r.Context(), consent.RecipientID)
	if err != nil {
		log.Println("openbanking: recipient lookup:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not revoke consent")
		return
	}
	writeJSON(w, http.StatusOK, s.view(consent, rec))
}

type accessView struct {
	Endpoint   string    `json:"endpoint"`
	AccountID  *int64    `json:"accountId,omitempty"`
	Outcome    string    `json:"outcome"`
	Reason     string    `json:"reason,omitempty"`
	StatusCode int       `json:"statusCode"`
	AccessedAt time.Time `json:"accessedAt"`
}

// dataAccess lists the audit of recipient reads under one of the customer's consents.
func (s *Server) dataAccess(w http.ResponseWriter, r *http.Request) {
	userID, ok := s.customer(w, r)
	if !ok {
		return
	}
	entries, err := s.Repo.AccessLog(r.Context(), userID, r.PathValue("id"), 200)
	if err != nil {
		log.Println("openbanking: access log:", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "could not read data access log")
		return
	}
	items := make([]accessView, 0, len(entries))
	for _, e := range entries {
		items = append(items, accessView{Endpoint: e.Endpoint, AccountID: e.AccountID, Outcome: e.Outcome, Reason: e.Reason, StatusCode: e.StatusCode, AccessedAt: e.AccessedAt})
	}
	writeJSON(w, http.StatusOK, map[string]any{"accesses": items})
}
