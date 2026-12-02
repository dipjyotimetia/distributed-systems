// Package auth validates customer JWTs, issues and verifies the short-lived
// recipient access tokens, and mints the internal read-only JWT used to call the
// banking APIs on behalf of a consenting customer.
package auth

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
)

const (
	// InternalAudience marks tokens minted by this service for calls to the
	// accounts and transactions APIs. Customer endpoints refuse it.
	InternalAudience = "openbanking-internal"
	// RecipientAudience marks the access tokens issued at the token endpoint.
	RecipientAudience = "openbanking-cds"
	issuer            = "openbanking-service"
	// InternalRole is the only role an internal token carries. The downstream
	// services grant ROLE_<role> and expose no write or admin path to it.
	InternalRole = "OPENBANKING_READ"
)

var ErrUnauthenticated = errors.New("unauthenticated")

type customerClaims struct {
	// UserID is a string in tokens issued by user-service but is accepted as a
	// number too, as the Java services do.
	UserID any `json:"userId"`
	Act    any `json:"act,omitempty"`
	jwt.RegisteredClaims
}

// Customer returns the user id of the customer JWT in the Authorization header.
// It is validated like the other Go services validate JWT_SECRET (HS256, exp
// required), and additionally refuses tokens minted by this service for
// recipient calls (act claim or internal audience), so those cannot be replayed
// against the customer endpoints.
func Customer(r *http.Request, secret []byte) (int64, error) {
	raw, ok := bearer(r)
	if !ok {
		return 0, ErrUnauthenticated
	}
	var claims customerClaims
	_, err := jwt.ParseWithClaims(raw, &claims, func(*jwt.Token) (any, error) { return secret, nil },
		jwt.WithValidMethods([]string{"HS256"}), jwt.WithExpirationRequired())
	if err != nil || claims.Act != nil {
		return 0, ErrUnauthenticated
	}
	for _, aud := range claims.Audience {
		if aud == InternalAudience || aud == RecipientAudience {
			return 0, ErrUnauthenticated
		}
	}
	var id int64
	switch v := claims.UserID.(type) {
	case string:
		id, err = strconv.ParseInt(v, 10, 64)
	case float64:
		id = int64(v)
		if float64(id) != v {
			err = errors.New("fractional user id")
		}
	default:
		err = errors.New("missing user id")
	}
	if err != nil || id < 1 {
		return 0, ErrUnauthenticated
	}
	return id, nil
}

// MintInternal returns a read-only JWT for the customer, signed with
// OPENBANKING_INTERNAL_SECRET (never the customer JWT_SECRET). It carries
// act.sub = the recipient client id, the openbanking-internal audience and a
// one-minute lifetime. accounts-service and transactions-service accept it only
// when aud matches, for GET requests to an explicit allowlist of read endpoints.
// See docs/open-banking.md.
func MintInternal(secret []byte, customerID int64, clientID string, now time.Time) (string, error) {
	claims := jwt.MapClaims{
		"iss":    issuer,
		"sub":    "openbanking:" + clientID,
		"aud":    []string{InternalAudience},
		"act":    map[string]string{"sub": clientID},
		"userId": customerID,
		"roles":  InternalRole,
		"scope":  "read-only",
		"iat":    now.Unix(),
		"exp":    now.Add(time.Minute).Unix(),
		"jti":    uuid.NewString(),
	}
	return jwt.NewWithClaims(jwt.SigningMethodHS256, claims).SignedString(secret)
}

// RecipientClaims are the verified contents of a recipient access token.
type RecipientClaims struct {
	ClientID  string
	ConsentID string
	// CertThumbprint is the cnf x5t#S256 value (base64url SHA-256 of the client
	// certificate) when the token is bound to an mTLS client certificate.
	CertThumbprint string
}

// Thumbprint returns the RFC 8705 x5t#S256 form of a certificate: the base64url
// SHA-256 of its DER encoding.
func Thumbprint(der []byte) string {
	sum := sha256.Sum256(der)
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// IssueRecipient signs an access token for the recipient bound to one consent.
// A non-empty certThumbprint binds it to that mTLS client certificate (cnf).
func IssueRecipient(secret []byte, clientID, consentID, certThumbprint string, ttl time.Duration, now time.Time) (string, error) {
	claims := jwt.MapClaims{
		"iss":        issuer,
		"sub":        clientID,
		"aud":        []string{RecipientAudience},
		"consent_id": consentID,
		"iat":        now.Unix(),
		"exp":        now.Add(ttl).Unix(),
		"jti":        uuid.NewString(),
	}
	if certThumbprint != "" {
		claims["cnf"] = map[string]string{"x5t#S256": certThumbprint}
	}
	return jwt.NewWithClaims(jwt.SigningMethodHS256, claims).SignedString(secret)
}

// Recipient verifies the bearer recipient token on r.
func Recipient(r *http.Request, secret []byte, now time.Time) (RecipientClaims, error) {
	raw, ok := bearer(r)
	if !ok {
		return RecipientClaims{}, ErrUnauthenticated
	}
	var claims jwt.MapClaims
	_, err := jwt.ParseWithClaims(raw, &claims, func(*jwt.Token) (any, error) { return secret, nil },
		jwt.WithValidMethods([]string{"HS256"}), jwt.WithExpirationRequired(),
		jwt.WithAudience(RecipientAudience), jwt.WithIssuer(issuer), jwt.WithTimeFunc(func() time.Time { return now }))
	if err != nil {
		return RecipientClaims{}, ErrUnauthenticated
	}
	sub, _ := claims["sub"].(string)
	consent, _ := claims["consent_id"].(string)
	if sub == "" || consent == "" {
		return RecipientClaims{}, ErrUnauthenticated
	}
	out := RecipientClaims{ClientID: sub, ConsentID: consent}
	if cnf, ok := claims["cnf"].(map[string]any); ok {
		out.CertThumbprint, _ = cnf["x5t#S256"].(string)
		if out.CertThumbprint == "" {
			return RecipientClaims{}, ErrUnauthenticated
		}
	} else if claims["cnf"] != nil {
		return RecipientClaims{}, ErrUnauthenticated
	}
	return out, nil
}

// NewSecret returns a random 256-bit client secret and its stored hash. The
// secret is machine generated with full entropy, so a single SHA-256 is an
// adequate verifier (no password-stretching is needed); it is shown once.
func NewSecret() (secret, hash string, err error) {
	buf := make([]byte, 32)
	if _, err = rand.Read(buf); err != nil {
		return "", "", fmt.Errorf("generate secret: %w", err)
	}
	secret = base64.RawURLEncoding.EncodeToString(buf)
	return secret, HashSecret(secret), nil
}

// HashSecret returns the hex SHA-256 of a client secret.
func HashSecret(secret string) string {
	sum := sha256.Sum256([]byte(secret))
	return hex.EncodeToString(sum[:])
}

// SecretMatches compares a presented secret with a stored hash in constant time.
func SecretMatches(presented, storedHash string) bool {
	return subtle.ConstantTimeCompare([]byte(HashSecret(presented)), []byte(storedHash)) == 1
}

func bearer(r *http.Request) (string, bool) {
	scheme, token, ok := strings.Cut(r.Header.Get("Authorization"), " ")
	if !ok || !strings.EqualFold(scheme, "Bearer") || token == "" {
		return "", false
	}
	return token, true
}
