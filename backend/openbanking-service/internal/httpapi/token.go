package httpapi

import (
	"errors"
	"log"
	"net/http"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
)

type oauthError struct {
	Error       string `json:"error"`
	Description string `json:"error_description,omitempty"`
}

type tokenResponse struct {
	AccessToken string `json:"access_token"`
	TokenType   string `json:"token_type"`
	ExpiresIn   int    `json:"expires_in"`
	Scope       string `json:"scope"`
	// ConsentID mirrors the CDR cdr_arrangement_id claim.
	ConsentID string `json:"cdr_arrangement_id"`
}

// dummyHash is compared when the client id is unknown so that unknown and
// wrong-secret clients take the same path.
var dummyHash = auth.HashSecret("no-such-recipient")

// token is the simplified client-credentials token endpoint. The recipient names
// the consent it wants a token for; the token is bound to that consent id. A real
// CDR recipient authenticates with private_key_jwt or mTLS over FAPI and obtains
// the arrangement through a PAR + authorisation-code flow; this profile does not.
func (s *Server) token(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 1<<16)
	if err := r.ParseForm(); err != nil {
		writeJSON(w, http.StatusBadRequest, oauthError{Error: "invalid_request"})
		return
	}
	if r.PostForm.Get("grant_type") != "client_credentials" {
		writeJSON(w, http.StatusBadRequest, oauthError{Error: "unsupported_grant_type"})
		return
	}
	rec, certThumbprint, ok := s.authenticateRecipient(w, r)
	if !ok {
		return
	}
	consentID := r.PostForm.Get("consent_id")
	consent, err := s.Repo.Consent(r.Context(), consentID)
	switch {
	case errors.Is(err, domain.ErrNotFound) || (err == nil && consent.RecipientID != rec.ID):
		writeJSON(w, http.StatusBadRequest, oauthError{Error: "invalid_grant", Description: "unknown consent"})
		return
	case err != nil:
		log.Println("openbanking: consent lookup:", err)
		writeJSON(w, http.StatusInternalServerError, oauthError{Error: "server_error"})
		return
	}
	if status := consent.EffectiveStatus(s.now()); status != domain.StatusActive {
		writeJSON(w, http.StatusBadRequest, oauthError{Error: "invalid_grant", Description: "consent is " + status})
		return
	}
	token, err := auth.IssueRecipient(s.Config.TokenSecret, rec.ClientID, consent.ID, certThumbprint, s.ttl(), s.now())
	if err != nil {
		log.Println("openbanking: issue token:", err)
		writeJSON(w, http.StatusInternalServerError, oauthError{Error: "server_error"})
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, tokenResponse{
		AccessToken: token, TokenType: "Bearer", ExpiresIn: int(s.ttl().Seconds()),
		Scope: joinScopes(consent.Scopes), ConsentID: consent.ID,
	})
}

func joinScopes(scopes []string) string {
	out := ""
	for i, scope := range scopes {
		if i > 0 {
			out += " "
		}
		out += scope
	}
	return out
}

// authenticateRecipient identifies the recipient by a verified mTLS client
// certificate, or by client_id and client_secret (HTTP Basic or form). For a
// certificate it requires both the registered subject and the pinned SHA-256
// thumbprint, and returns that thumbprint so the token can be bound to it.
func (s *Server) authenticateRecipient(w http.ResponseWriter, r *http.Request) (domain.Recipient, string, bool) {
	fail := func() (domain.Recipient, string, bool) {
		w.Header().Set("WWW-Authenticate", `Basic realm="openbanking"`)
		writeJSON(w, http.StatusUnauthorized, oauthError{Error: "invalid_client"})
		return domain.Recipient{}, "", false
	}
	serverError := func(err error) (domain.Recipient, string, bool) {
		log.Println("openbanking: recipient lookup:", err)
		writeJSON(w, http.StatusInternalServerError, oauthError{Error: "server_error"})
		return domain.Recipient{}, "", false
	}
	clientID, secret, hasBasic := r.BasicAuth()
	if !hasBasic {
		clientID, secret = r.PostForm.Get("client_id"), r.PostForm.Get("client_secret")
	}
	if r.TLS != nil && len(r.TLS.VerifiedChains) > 0 && len(r.TLS.PeerCertificates) > 0 {
		cert := r.TLS.PeerCertificates[0]
		rec, err := s.Repo.RecipientByMTLSSubject(r.Context(), cert.Subject.CommonName)
		if err == nil {
			thumbprint := auth.Thumbprint(cert.Raw)
			if rec.Active && rec.MTLSThumbprint != "" && rec.MTLSThumbprint == thumbprint && (clientID == "" || clientID == rec.ClientID) {
				return rec, thumbprint, true
			}
			return fail()
		}
		if !errors.Is(err, domain.ErrNotFound) {
			return serverError(err)
		}
	}
	if clientID == "" || secret == "" {
		return fail()
	}
	rec, err := s.Repo.RecipientByClientID(r.Context(), clientID)
	if err != nil && !errors.Is(err, domain.ErrNotFound) {
		return serverError(err)
	}
	stored := rec.SecretHash
	if err != nil || stored == "" {
		stored = dummyHash
	}
	matched := auth.SecretMatches(secret, stored)
	if err != nil || !matched || !rec.Active || rec.SecretHash == "" {
		return fail()
	}
	return rec, "", true
}
