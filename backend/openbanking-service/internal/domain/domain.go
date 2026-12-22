// Package domain holds the open banking consent model and its validation rules.
package domain

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"time"

	"github.com/google/uuid"
)

// Scopes follow the Australian CDR naming for the data clusters this service exposes.
const (
	ScopeAccountsBasicRead    = "bank:accounts.basic:read"
	ScopeAccountsBalancesRead = "bank:accounts.balances:read"
	ScopeTransactionsRead     = "bank:transactions:read"
)

// MaxSharingDuration is the CDR limit on a sharing arrangement: 12 months.
const MaxSharingDuration = 365 * 24 * time.Hour

const (
	StatusActive  = "ACTIVE"
	StatusRevoked = "REVOKED"
	StatusExpired = "EXPIRED"
)

var (
	ErrNotFound   = errors.New("not found")
	ErrDuplicate  = errors.New("already exists")
	ErrInactive   = errors.New("consent is not active")
	ErrValidation = errors.New("validation failed")
)

// ValidID reports whether id is a UUID. Lookups by an id that is not one are
// "not found" without reaching the database.
func ValidID(id string) bool {
	_, err := uuid.Parse(id)
	return err == nil
}

var knownScopes = []string{ScopeAccountsBasicRead, ScopeAccountsBalancesRead, ScopeTransactionsRead}

// Recipient is a registered accredited data recipient. Authentication is by
// client secret (only a hash is stored) or by the subject common name of a
// verified mTLS client certificate.
type Recipient struct {
	ID          string
	ClientID    string
	Name        string
	SecretHash  string
	MTLSSubject string
	// MTLSThumbprint pins the client certificate: base64url SHA-256 of its DER
	// encoding (RFC 8705 x5t#S256). Set whenever MTLSSubject is.
	MTLSThumbprint string
	Active         bool
	CreatedAt      time.Time
}

// Consent is the customer's authorisation for one recipient to read the listed
// scopes on the listed accounts until ExpiresAt, unless revoked earlier.
type Consent struct {
	ID          string
	CustomerID  int64
	RecipientID string
	Scopes      []string
	AccountIDs  []int64
	// Status is the stored status. Use EffectiveStatus to account for expiry.
	Status    string
	CreatedAt time.Time
	ExpiresAt time.Time
	RevokedAt *time.Time
}

// EffectiveStatus reports EXPIRED for an ACTIVE consent whose sharing period has
// ended, so expiry takes effect at ExpiresAt without waiting for a sweep.
func (c Consent) EffectiveStatus(now time.Time) string {
	if c.Status == StatusActive && !now.Before(c.ExpiresAt) {
		return StatusExpired
	}
	return c.Status
}

func (c Consent) HasScope(scope string) bool { return slices.Contains(c.Scopes, scope) }

func (c Consent) HasAccount(id int64) bool { return slices.Contains(c.AccountIDs, id) }

// AccessEntry is one row of the data-access audit.
type AccessEntry struct {
	ID          int64
	ConsentID   string
	RecipientID string
	CustomerID  int64
	Endpoint    string
	AccountID   *int64
	Outcome     string
	Reason      string
	StatusCode  int
	AccessedAt  time.Time
}

// Repository is the persistence the HTTP layer needs. store.Postgres implements it.
type Repository interface {
	CreateRecipient(ctx context.Context, r Recipient) (Recipient, error)
	// ActiveRecipients lists recipients that can receive a consent, by name.
	ActiveRecipients(ctx context.Context) ([]Recipient, error)
	RecipientByID(ctx context.Context, id string) (Recipient, error)
	RecipientByClientID(ctx context.Context, clientID string) (Recipient, error)
	RecipientByMTLSSubject(ctx context.Context, subject string) (Recipient, error)

	CreateConsent(ctx context.Context, c Consent) (Consent, error)
	Consent(ctx context.Context, id string) (Consent, error)
	ConsentsByCustomer(ctx context.Context, customerID int64) ([]Consent, error)
	// RevokeConsent revokes an ACTIVE, unexpired consent owned by the customer and
	// is idempotent for one that is already revoked or expired. A consent owned by
	// someone else is ErrNotFound.
	RevokeConsent(ctx context.Context, customerID int64, id string, now time.Time) (Consent, error)
	// UpdateConsent replaces scopes, accounts and expiry of an ACTIVE, unexpired consent.
	// ErrNotFound when it is not the customer's. ErrInactive when it is no longer active.
	UpdateConsent(ctx context.Context, c Consent, now time.Time) (Consent, error)
	// ExpireDue persists EXPIRED for consents past their sharing period.
	ExpireDue(ctx context.Context, now time.Time) (int64, error)

	RecordAccess(ctx context.Context, e AccessEntry) error
	// AccessLog returns the newest-first audit rows of one of the customer's consents.
	AccessLog(ctx context.Context, customerID int64, consentID string, limit int) ([]AccessEntry, error)
}

const (
	OutcomeGranted = "GRANTED"
	OutcomeDenied  = "DENIED"
)

// NewConsent validates a consent request and returns the normalised scopes,
// sorted and de-duplicated account ids and the expiry.
func NewConsent(scopes []string, accountIDs []int64, duration time.Duration, now time.Time) (normScopes []string, normAccounts []int64, expires time.Time, err error) {
	if len(scopes) == 0 {
		return nil, nil, time.Time{}, fmt.Errorf("%w: at least one scope is required", ErrValidation)
	}
	for _, scope := range scopes {
		if !slices.Contains(knownScopes, scope) {
			return nil, nil, time.Time{}, fmt.Errorf("%w: unknown scope %q", ErrValidation, scope)
		}
		if !slices.Contains(normScopes, scope) {
			normScopes = append(normScopes, scope)
		}
	}
	slices.Sort(normScopes)
	// As in the CDR, balances and transactions are only shareable together with
	// the basic account data that identifies the accounts.
	for _, scope := range []string{ScopeAccountsBalancesRead, ScopeTransactionsRead} {
		if slices.Contains(normScopes, scope) && !slices.Contains(normScopes, ScopeAccountsBasicRead) {
			return nil, nil, time.Time{}, fmt.Errorf("%w: %s requires %s", ErrValidation, scope, ScopeAccountsBasicRead)
		}
	}
	if len(accountIDs) == 0 {
		return nil, nil, time.Time{}, fmt.Errorf("%w: at least one account is required", ErrValidation)
	}
	for _, id := range accountIDs {
		if id < 1 {
			return nil, nil, time.Time{}, fmt.Errorf("%w: invalid account id %d", ErrValidation, id)
		}
		if !slices.Contains(normAccounts, id) {
			normAccounts = append(normAccounts, id)
		}
	}
	slices.Sort(normAccounts)
	if duration <= 0 || duration > MaxSharingDuration {
		return nil, nil, time.Time{}, fmt.Errorf("%w: sharing duration must be between 1 second and 365 days", ErrValidation)
	}
	return normScopes, normAccounts, now.Add(duration), nil
}

// Amend changes an active consent. Nil scopes or accounts keep the current values.
// A new sharing duration may only shorten the period: the new expiry cannot be later
// than the one the customer already granted.
func Amend(current Consent, scopes []string, accounts []int64, duration *time.Duration, now time.Time) (Consent, error) {
	if current.EffectiveStatus(now) != StatusActive {
		return Consent{}, ErrInactive
	}
	useScopes, useAccounts := current.Scopes, current.AccountIDs
	if scopes != nil {
		useScopes = scopes
	}
	if accounts != nil {
		useAccounts = accounts
	}
	remain := current.ExpiresAt.Sub(now)
	if remain < time.Second {
		remain = time.Second
	}
	normScopes, normAccounts, _, err := NewConsent(useScopes, useAccounts, remain, now)
	if err != nil {
		return Consent{}, err
	}
	next := current
	next.Scopes, next.AccountIDs = normScopes, normAccounts
	if duration == nil {
		return next, nil
	}
	if *duration < time.Second {
		return Consent{}, fmt.Errorf("%w: sharing duration must be at least 1 second", ErrValidation)
	}
	expires := now.Add(*duration)
	if expires.After(current.ExpiresAt) {
		return Consent{}, fmt.Errorf("%w: sharing period cannot be extended", ErrValidation)
	}
	next.ExpiresAt = expires
	return next, nil
}
