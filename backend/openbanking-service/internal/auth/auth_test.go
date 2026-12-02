package auth

import (
	"net/http/httptest"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

var (
	secret = []byte("jwt-secret-jwt-secret-jwt-secret-12")
	now    = time.Date(2026, 6, 1, 10, 0, 0, 0, time.UTC)
)

func TestMintInternalClaims(t *testing.T) {
	raw, err := MintInternal(secret, 42, "rcp_abc", now)
	if err != nil {
		t.Fatal(err)
	}
	var claims jwt.MapClaims
	if _, err := jwt.ParseWithClaims(raw, &claims, func(*jwt.Token) (any, error) { return secret, nil },
		jwt.WithValidMethods([]string{"HS256"}), jwt.WithTimeFunc(func() time.Time { return now })); err != nil {
		t.Fatal(err)
	}
	if claims["userId"].(float64) != 42 || claims["roles"] != InternalRole || claims["sub"] != "openbanking:rcp_abc" {
		t.Errorf("claims %v", claims)
	}
	if act := claims["act"].(map[string]any); act["sub"] != "rcp_abc" {
		t.Errorf("act %v", act)
	}
	if aud := claims["aud"].([]any); len(aud) != 1 || aud[0] != InternalAudience {
		t.Errorf("aud %v", aud)
	}
	if exp := time.Unix(int64(claims["exp"].(float64)), 0); exp.Sub(now) != time.Minute {
		t.Errorf("lifetime %v", exp.Sub(now))
	}
	if claims["jti"] == "" {
		t.Error("no jti")
	}
}

func TestCustomerAcceptsStringAndNumericUserID(t *testing.T) {
	for name, userID := range map[string]any{"string": "42", "number": 42} {
		raw, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": userID, "exp": time.Now().Add(time.Hour).Unix()}).SignedString(secret)
		r := httptest.NewRequest("GET", "/", nil)
		r.Header.Set("Authorization", "Bearer "+raw)
		if id, err := Customer(r, secret); err != nil || id != 42 {
			t.Errorf("%s: %d %v", name, id, err)
		}
	}
}

func TestCustomerRejects(t *testing.T) {
	sign := func(method jwt.SigningMethod, key any, claims jwt.MapClaims) string {
		raw, err := jwt.NewWithClaims(method, claims).SignedString(key)
		if err != nil {
			t.Fatal(err)
		}
		return raw
	}
	exp := time.Now().Add(time.Hour).Unix()
	for name, raw := range map[string]string{
		"hs384":         sign(jwt.SigningMethodHS384, secret, jwt.MapClaims{"userId": "1", "exp": exp}),
		"none":          sign(jwt.SigningMethodNone, jwt.UnsafeAllowNoneSignatureType, jwt.MapClaims{"userId": "1", "exp": exp}),
		"zero user":     sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"userId": "0", "exp": exp}),
		"fractional":    sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"userId": 1.5, "exp": exp}),
		"no user":       sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"exp": exp}),
		"internal aud":  sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"userId": "1", "exp": exp, "aud": []string{InternalAudience}}),
		"recipient aud": sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"userId": "1", "exp": exp, "aud": []string{RecipientAudience}}),
		"act claim":     sign(jwt.SigningMethodHS256, secret, jwt.MapClaims{"userId": "1", "exp": exp, "act": map[string]string{"sub": "x"}}),
	} {
		r := httptest.NewRequest("GET", "/", nil)
		r.Header.Set("Authorization", "Bearer "+raw)
		if _, err := Customer(r, secret); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Authorization", "Basic abc")
	if _, err := Customer(r, secret); err == nil {
		t.Error("non-bearer accepted")
	}
}

func TestRecipientTokenRoundTrip(t *testing.T) {
	key := []byte("recipient-secret-recipient-secret-12")
	raw, err := IssueRecipient(key, "rcp_abc", "consent-1", "", 5*time.Minute, now)
	if err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Authorization", "Bearer "+raw)
	got, err := Recipient(r, key, now.Add(time.Minute))
	if err != nil || got.ClientID != "rcp_abc" || got.ConsentID != "consent-1" {
		t.Fatalf("%+v %v", got, err)
	}
	if _, err := Recipient(r, key, now.Add(5*time.Minute+time.Second)); err == nil {
		t.Error("expired token accepted")
	}
	if _, err := Recipient(r, secret, now); err == nil {
		t.Error("token verified with another key")
	}
}

func TestSecrets(t *testing.T) {
	secretA, hashA, err := NewSecret()
	if err != nil {
		t.Fatal(err)
	}
	secretB, _, _ := NewSecret()
	if secretA == secretB || len(secretA) < 40 {
		t.Error("secrets are not random enough")
	}
	if hashA == secretA || !SecretMatches(secretA, hashA) || SecretMatches(secretB, hashA) || SecretMatches("", hashA) {
		t.Error("secret verification wrong")
	}
}

func TestCertificateBoundRecipientToken(t *testing.T) {
	key := []byte("recipient-secret-recipient-secret-12")
	thumb := Thumbprint([]byte("der-bytes"))
	if len(thumb) != 43 || thumb != Thumbprint([]byte("der-bytes")) || thumb == Thumbprint([]byte("other")) {
		t.Fatalf("thumbprint %q", thumb)
	}
	raw, err := IssueRecipient(key, "rcp_abc", "consent-1", thumb, time.Minute, now)
	if err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Authorization", "Bearer "+raw)
	got, err := Recipient(r, key, now)
	if err != nil || got.CertThumbprint != thumb {
		t.Fatalf("%+v %v", got, err)
	}
	plain, _ := IssueRecipient(key, "rcp_abc", "consent-1", "", time.Minute, now)
	r.Header.Set("Authorization", "Bearer "+plain)
	if got, err := Recipient(r, key, now); err != nil || got.CertThumbprint != "" {
		t.Fatalf("%+v %v", got, err)
	}
	// A malformed cnf is refused rather than ignored.
	bad, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{
		"iss": "openbanking-service", "aud": []string{RecipientAudience}, "sub": "rcp_abc", "consent_id": "c",
		"exp": now.Add(time.Minute).Unix(), "cnf": "oops",
	}).SignedString(key)
	r.Header.Set("Authorization", "Bearer "+bad)
	if _, err := Recipient(r, key, now); err == nil {
		t.Error("malformed cnf accepted")
	}
}
