package domain

import (
	"errors"
	"reflect"
	"testing"
	"time"
)

var now = time.Date(2026, 6, 1, 0, 0, 0, 0, time.UTC)

func TestNewConsentNormalises(t *testing.T) {
	scopes, accounts, expires, err := NewConsent(
		[]string{ScopeTransactionsRead, ScopeAccountsBasicRead, ScopeTransactionsRead}, []int64{9, 3, 9}, 48*time.Hour, now)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(scopes, []string{ScopeAccountsBasicRead, ScopeTransactionsRead}) || !reflect.DeepEqual(accounts, []int64{3, 9}) {
		t.Errorf("scopes %v accounts %v", scopes, accounts)
	}
	if !expires.Equal(now.Add(48 * time.Hour)) {
		t.Errorf("expires %v", expires)
	}
}

func TestNewConsentRejects(t *testing.T) {
	for name, tc := range map[string]struct {
		scopes   []string
		accounts []int64
		d        time.Duration
	}{
		"no scopes":         {nil, []int64{1}, time.Hour},
		"unknown scope":     {[]string{"bank:accounts.detail:read"}, []int64{1}, time.Hour},
		"transactions only": {[]string{ScopeTransactionsRead}, []int64{1}, time.Hour},
		"balances only":     {[]string{ScopeAccountsBalancesRead}, []int64{1}, time.Hour},
		"no accounts":       {[]string{ScopeAccountsBasicRead}, nil, time.Hour},
		"bad account":       {[]string{ScopeAccountsBasicRead}, []int64{0}, time.Hour},
		"zero duration":     {[]string{ScopeAccountsBasicRead}, []int64{1}, 0},
		"negative duration": {[]string{ScopeAccountsBasicRead}, []int64{1}, -time.Hour},
		"over 12 months":    {[]string{ScopeAccountsBasicRead}, []int64{1}, MaxSharingDuration + time.Second},
	} {
		if _, _, _, err := NewConsent(tc.scopes, tc.accounts, tc.d, now); !errors.Is(err, ErrValidation) {
			t.Errorf("%s: %v", name, err)
		}
	}
	if _, _, _, err := NewConsent([]string{ScopeAccountsBasicRead}, []int64{1}, MaxSharingDuration, now); err != nil {
		t.Errorf("exactly 12 months rejected: %v", err)
	}
}

func TestEffectiveStatus(t *testing.T) {
	c := Consent{Status: StatusActive, ExpiresAt: now.Add(time.Hour)}
	if got := c.EffectiveStatus(now); got != StatusActive {
		t.Errorf("before expiry: %s", got)
	}
	if got := c.EffectiveStatus(c.ExpiresAt); got != StatusExpired {
		t.Errorf("at expiry: %s", got)
	}
	c.Status = StatusRevoked
	if got := c.EffectiveStatus(now.Add(24 * time.Hour)); got != StatusRevoked {
		t.Errorf("revoked consent after expiry reports %s", got)
	}
}
