package httpapi

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/bank"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/golang-jwt/jwt/v5"
)

var (
	jwtSecret   = []byte("test-jwt-secret-test-jwt-secret-1234")
	tokenSecret = []byte("test-token-secret-test-token-secret")
	t0          = time.Date(2026, 6, 1, 10, 0, 0, 0, time.UTC)
)

// memRepo is an in-memory domain.Repository.
type memRepo struct {
	mu         sync.Mutex
	recipients map[string]domain.Recipient
	consents   map[string]domain.Consent
	log        []domain.AccessEntry
	failAudit  bool
}

func newMemRepo() *memRepo {
	return &memRepo{recipients: map[string]domain.Recipient{}, consents: map[string]domain.Consent{}}
}

func (m *memRepo) CreateRecipient(_ context.Context, r domain.Recipient) (domain.Recipient, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, existing := range m.recipients {
		if r.MTLSSubject != "" && existing.MTLSSubject == r.MTLSSubject {
			return domain.Recipient{}, domain.ErrDuplicate
		}
	}
	m.recipients[r.ID] = r
	return r, nil
}

func (m *memRepo) find(match func(domain.Recipient) bool) (domain.Recipient, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, r := range m.recipients {
		if match(r) {
			return r, nil
		}
	}
	return domain.Recipient{}, domain.ErrNotFound
}

func (m *memRepo) ActiveRecipients(context.Context) ([]domain.Recipient, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []domain.Recipient
	for _, r := range m.recipients {
		if r.Active {
			out = append(out, r)
		}
	}
	return out, nil
}

func (m *memRepo) RecipientByID(_ context.Context, id string) (domain.Recipient, error) {
	return m.find(func(r domain.Recipient) bool { return r.ID == id })
}

func (m *memRepo) RecipientByClientID(_ context.Context, id string) (domain.Recipient, error) {
	return m.find(func(r domain.Recipient) bool { return r.ClientID == id })
}

func (m *memRepo) RecipientByMTLSSubject(_ context.Context, s string) (domain.Recipient, error) {
	return m.find(func(r domain.Recipient) bool { return r.MTLSSubject != "" && r.MTLSSubject == s })
}

func (m *memRepo) CreateConsent(_ context.Context, c domain.Consent) (domain.Consent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.consents[c.ID] = c
	return c, nil
}

func (m *memRepo) Consent(_ context.Context, id string) (domain.Consent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.consents[id]
	if !ok {
		return domain.Consent{}, domain.ErrNotFound
	}
	return c, nil
}

func (m *memRepo) ConsentsByCustomer(_ context.Context, customer int64) ([]domain.Consent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []domain.Consent
	for _, c := range m.consents {
		if c.CustomerID == customer {
			out = append(out, c)
		}
	}
	return out, nil
}

func (m *memRepo) RevokeConsent(_ context.Context, customer int64, id string, now time.Time) (domain.Consent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.consents[id]
	if !ok || c.CustomerID != customer {
		return domain.Consent{}, domain.ErrNotFound
	}
	if c.Status == domain.StatusActive && now.Before(c.ExpiresAt) {
		c.Status, c.RevokedAt = domain.StatusRevoked, &now
		m.consents[id] = c
	}
	return c, nil
}

func (m *memRepo) UpdateConsent(_ context.Context, next domain.Consent, now time.Time) (domain.Consent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.consents[next.ID]
	if !ok || c.CustomerID != next.CustomerID {
		return domain.Consent{}, domain.ErrNotFound
	}
	if c.EffectiveStatus(now) != domain.StatusActive {
		return domain.Consent{}, domain.ErrInactive
	}
	c.Scopes, c.AccountIDs, c.ExpiresAt = next.Scopes, next.AccountIDs, next.ExpiresAt
	m.consents[next.ID] = c
	return c, nil
}

func (m *memRepo) ExpireDue(context.Context, time.Time) (int64, error) { return 0, nil }

func (m *memRepo) RecordAccess(_ context.Context, e domain.AccessEntry) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.failAudit {
		return context.DeadlineExceeded
	}
	m.log = append(m.log, e)
	return nil
}

func (m *memRepo) AccessLog(_ context.Context, customer int64, consentID string, _ int) ([]domain.AccessEntry, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []domain.AccessEntry
	for i := len(m.log) - 1; i >= 0; i-- {
		if e := m.log[i]; e.ConsentID == consentID && e.CustomerID == customer {
			out = append(out, e)
		}
	}
	return out, nil
}

func (m *memRepo) entries() []domain.AccessEntry {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]domain.AccessEntry(nil), m.log...)
}

// fakeBank serves fixed data per customer and records the calls it receives.
type fakeBank struct {
	accounts    map[int64][]bank.Account
	txs         map[int64][]bank.Transaction // by account id, newest first
	balances    map[int64]bank.Balance
	calls       []string
	err         error
	balanceErr  error
	lastQuery   bank.TxQuery
	hadDeadline bool
}

func (f *fakeBank) Accounts(_ context.Context, customer int64, actor string) ([]bank.Account, error) {
	f.calls = append(f.calls, "accounts:"+actor)
	return f.accounts[customer], f.err
}

func (f *fakeBank) Transactions(ctx context.Context, _ int64, actor string, q bank.TxQuery) (bank.TxPage, error) {
	_, f.hadDeadline = ctx.Deadline()
	f.calls = append(f.calls, "transactions:"+actor)
	if f.err != nil {
		return bank.TxPage{}, f.err
	}
	f.lastQuery = q
	all := f.txs[q.AccountID]
	start := min(q.Offset, len(all))
	end := min(start+q.Limit, len(all))
	return bank.TxPage{Items: all[start:end], TotalElements: len(all), TotalPages: (len(all) + 99) / 100}, nil
}

func (f *fakeBank) Transaction(_ context.Context, _ int64, actor string, id int64) (bank.Transaction, error) {
	f.calls = append(f.calls, "transaction:"+actor)
	if f.err != nil {
		return bank.Transaction{}, f.err
	}
	for _, txs := range f.txs {
		for _, item := range txs {
			if item.ID == id {
				return item, nil
			}
		}
	}
	return bank.Transaction{}, bank.ErrNotFound
}

func (f *fakeBank) Balance(_ context.Context, _ int64, actor string, accountID int64) (bank.Balance, error) {
	f.calls = append(f.calls, "balance:"+actor)
	if f.balanceErr != nil {
		return bank.Balance{}, f.balanceErr
	}
	if f.err != nil {
		return bank.Balance{}, f.err
	}
	balance, ok := f.balances[accountID]
	if !ok {
		return bank.Balance{}, bank.ErrUpstream
	}
	return balance, nil
}

type fixture struct {
	t      *testing.T
	repo   *memRepo
	bank   *fakeBank
	server *Server
	now    time.Time
	h      http.Handler
	// recipient credentials
	clientID, secret string
}

const customerID int64 = 42

func newFixture(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{t: t, repo: newMemRepo(), now: t0}
	f.bank = &fakeBank{
		accounts: map[int64][]bank.Account{
			customerID: {
				{ID: 1, AccountNumber: "ACC0000001111", AccountType: "CHECKING", Currency: "AUD", Status: "ACTIVE", CreatedAt: "2026-01-02T03:04:05.123456"},
				{ID: 2, AccountNumber: "ACC0000002222", AccountType: "SAVINGS", Currency: "AUD", Status: "ACTIVE"},
				{ID: 3, AccountNumber: "ACC0000003333", AccountType: "CREDIT", Currency: "AUD", Status: "CLOSED"},
			},
			7: {{ID: 99, AccountNumber: "ACC0000009999", AccountType: "CHECKING", Currency: "AUD", Status: "ACTIVE"}},
		},
		txs: map[int64][]bank.Transaction{},
	}
	for i := 0; i < 5; i++ {
		from := int64(1)
		f.bank.txs[1] = append(f.bank.txs[1], bank.Transaction{
			ID: int64(100 - i), FromAccountID: &from, Amount: json.Number("12.50"), Type: "TRANSFER", Status: "COMPLETED",
			CreatedAt: t0.Add(-time.Duration(i) * time.Hour).Format("2006-01-02T15:04:05"), Description: "Rent",
		})
	}
	f.bank.txs[2] = []bank.Transaction{{ID: 7, ToAccountID: ptr(int64(2)), Amount: json.Number("300"), Type: "DEPOSIT", Status: "COMPLETED", CreatedAt: "2026-05-30T08:00:00.123456"}}
	f.server = &Server{
		Repo: f.repo, Bank: f.bank, Now: func() time.Time { return f.now },
		Config: Config{JWTSecret: jwtSecret, TokenSecret: tokenSecret, AdminIDs: map[int64]bool{1: true}, PublicURL: "https://bank.test"},
	}
	f.h = f.server.Handler()

	// Admin registers a recipient and receives its secret once.
	rec := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Budget App"}, http.StatusCreated)
	f.clientID, f.secret = rec["clientId"].(string), rec["clientSecret"].(string)
	return f
}

func ptr[T any](v T) *T { return &v }

func (f *fixture) customerJWT(id int64) string {
	token, err := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{
		"userId": strconv.FormatInt(id, 10), "sub": "user", "exp": time.Now().Add(time.Hour).Unix(),
	}).SignedString(jwtSecret)
	if err != nil {
		f.t.Fatal(err)
	}
	return token
}

func (f *fixture) request(method, path, bearer string, body any, headers ...string) *httptest.ResponseRecorder {
	var reader *bytes.Reader
	switch b := body.(type) {
	case nil:
		reader = bytes.NewReader(nil)
	case url.Values:
		reader = bytes.NewReader([]byte(b.Encode()))
	default:
		raw, _ := json.Marshal(b)
		reader = bytes.NewReader(raw)
	}
	req := httptest.NewRequest(method, path, reader)
	if _, form := body.(url.Values); form {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	} else if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	rr := httptest.NewRecorder()
	f.h.ServeHTTP(rr, req)
	return rr
}

func (f *fixture) do(method, path, bearer string, body any, want int) map[string]any {
	f.t.Helper()
	rr := f.request(method, path, bearer, body)
	if rr.Code != want {
		f.t.Fatalf("%s %s: status %d, want %d: %s", method, path, rr.Code, want, rr.Body)
	}
	var out map[string]any
	_ = json.Unmarshal(rr.Body.Bytes(), &out)
	return out
}

func (f *fixture) consent(scopes []string, accounts []int64, seconds int64) string {
	f.t.Helper()
	out := f.do("POST", "/api/v1/openbanking/consents", f.customerJWT(customerID), map[string]any{
		"recipientClientId": f.clientID, "scopes": scopes, "accountIds": accounts, "sharingDuration": seconds,
	}, http.StatusCreated)
	return out["id"].(string)
}

func (f *fixture) accessToken(consentID string) string {
	f.t.Helper()
	out := f.do("POST", "/cds-au/v1/token", "", url.Values{
		"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {consentID},
	}, http.StatusOK)
	return out["access_token"].(string)
}

func (f *fixture) cds(path, token string, headers ...string) *httptest.ResponseRecorder {
	return f.request("GET", path, token, nil, headers...)
}

func errCode(t *testing.T, rr *httptest.ResponseRecorder) string {
	t.Helper()
	var body errorEnvelope
	if err := json.Unmarshal(rr.Body.Bytes(), &body); err != nil || len(body.Errors) != 1 {
		t.Fatalf("not a CDR error body: %s", rr.Body)
	}
	return body.Errors[0].Code
}

var bothScopes = []string{domain.ScopeAccountsBasicRead, domain.ScopeTransactionsRead}

func TestConsentLifecycle(t *testing.T) {
	f := newFixture(t)
	jwtC := f.customerJWT(customerID)

	id := f.consent(bothScopes, []int64{2, 1, 1}, 3600)
	listed := f.do("GET", "/api/v1/openbanking/consents", jwtC, nil, http.StatusOK)["consents"].([]any)
	if len(listed) != 1 {
		t.Fatalf("listed %d consents", len(listed))
	}
	c := listed[0].(map[string]any)
	if c["id"] != id || c["status"] != "ACTIVE" || c["recipient"].(map[string]any)["name"] != "Budget App" {
		t.Fatalf("unexpected consent %v", c)
	}
	if got := c["accountIds"].([]any); len(got) != 2 || got[0].(float64) != 1 || got[1].(float64) != 2 {
		t.Fatalf("accounts not normalised: %v", got)
	}
	if other := f.do("GET", "/api/v1/openbanking/consents", f.customerJWT(7), nil, http.StatusOK)["consents"].([]any); len(other) != 0 {
		t.Fatal("another customer sees this consent")
	}

	narrowed := f.do("PATCH", "/api/v1/openbanking/consents/"+id, jwtC, map[string]any{
		"scopes": []string{domain.ScopeAccountsBasicRead}, "accountIds": []int64{1}, "sharingDuration": int64(1800),
	}, http.StatusOK)
	if narrowed["status"] != "ACTIVE" {
		t.Fatalf("amended %v", narrowed)
	}
	if got := narrowed["scopes"].([]any); len(got) != 1 || got[0] != domain.ScopeAccountsBasicRead {
		t.Fatalf("scopes %v", narrowed["scopes"])
	}
	if got := narrowed["accountIds"].([]any); len(got) != 1 || got[0].(float64) != 1 {
		t.Fatalf("accounts %v", narrowed["accountIds"])
	}
	extended := f.request("PATCH", "/api/v1/openbanking/consents/"+id, jwtC, map[string]any{"sharingDuration": int64(7200)})
	if extended.Code != http.StatusUnprocessableEntity {
		t.Fatalf("extension status %d %s", extended.Code, extended.Body)
	}
	foreign := f.request("PATCH", "/api/v1/openbanking/consents/"+id, f.customerJWT(7), map[string]any{"sharingDuration": int64(60)})
	if foreign.Code != http.StatusNotFound {
		t.Fatalf("foreign amend %d", foreign.Code)
	}

	token := f.accessToken(id)
	if rr := f.cds("/cds-au/v1/banking/accounts", token); rr.Code != http.StatusOK {
		t.Fatalf("active consent denied: %d %s", rr.Code, rr.Body)
	}

	// Another customer cannot revoke it and learns nothing about it.
	f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", f.customerJWT(7), nil, http.StatusNotFound)

	revoked := f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", jwtC, nil, http.StatusOK)
	if revoked["status"] != "REVOKED" || revoked["revokedAt"] == nil {
		t.Fatalf("not revoked: %v", revoked)
	}
	// Idempotent.
	f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", jwtC, nil, http.StatusOK)

	// The token issued before revocation stops working on the very next call.
	rr := f.cds("/cds-au/v1/banking/accounts", token)
	if rr.Code != http.StatusForbidden || errCode(t, rr) != errRevokedConsent {
		t.Fatalf("revoked consent served: %d %s", rr.Code, rr.Body)
	}
	// And no new token can be obtained.
	f.do("POST", "/cds-au/v1/token", "", url.Values{"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {id}}, http.StatusBadRequest)
}

func TestCustomerEndpointsRequireCustomerJWT(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 3600)
	recipientToken := f.accessToken(id)
	internal, _ := auth.MintInternal(jwtSecret, customerID, f.clientID, f.now)
	expired, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": "42", "exp": time.Now().Add(-time.Hour).Unix()}).SignedString(jwtSecret)
	noExp, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": "42"}).SignedString(jwtSecret)
	wrongKey, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": "42", "exp": time.Now().Add(time.Hour).Unix()}).SignedString([]byte("another-secret-another-secret-123456"))
	for name, bearer := range map[string]string{
		"none": "", "garbage": "x.y.z", "expired": expired, "no exp": noExp, "wrong key": wrongKey,
		"recipient token": recipientToken, "internal token": internal,
	} {
		if rr := f.request("GET", "/api/v1/openbanking/consents", bearer, nil); rr.Code != http.StatusUnauthorized {
			t.Errorf("%s: status %d", name, rr.Code)
		}
	}
	// A customer is not a recipient.
	if rr := f.cds("/cds-au/v1/banking/accounts", f.customerJWT(customerID)); rr.Code != http.StatusUnauthorized {
		t.Errorf("customer JWT accepted on CDS: %d", rr.Code)
	}
}

func TestCreateConsentValidation(t *testing.T) {
	f := newFixture(t)
	jwtC := f.customerJWT(customerID)
	valid := func() map[string]any {
		return map[string]any{"recipientClientId": f.clientID, "scopes": bothScopes, "accountIds": []int64{1}, "sharingDuration": 3600}
	}
	cases := map[string]func(map[string]any){
		"no scopes":               func(m map[string]any) { m["scopes"] = []string{} },
		"unknown scope":           func(m map[string]any) { m["scopes"] = []string{"bank:payees:read"} },
		"transactions alone":      func(m map[string]any) { m["scopes"] = []string{domain.ScopeTransactionsRead} },
		"no accounts":             func(m map[string]any) { m["accountIds"] = []int64{} },
		"account of someone else": func(m map[string]any) { m["accountIds"] = []int64{99} },
		"unknown account":         func(m map[string]any) { m["accountIds"] = []int64{12345} },
		"zero duration":           func(m map[string]any) { m["sharingDuration"] = 0 },
		"over 12 months":          func(m map[string]any) { m["sharingDuration"] = 365*24*3600 + 1 },
		"unknown recipient":       func(m map[string]any) { m["recipientClientId"] = "rcp_nope" },
	}
	for name, mutate := range cases {
		body := valid()
		mutate(body)
		if rr := f.request("POST", "/api/v1/openbanking/consents", jwtC, body); rr.Code != http.StatusUnprocessableEntity {
			t.Errorf("%s: status %d %s", name, rr.Code, rr.Body)
		}
	}
	// Exactly 12 months is allowed.
	body := valid()
	body["sharingDuration"] = 365 * 24 * 3600
	if rr := f.request("POST", "/api/v1/openbanking/consents", jwtC, body); rr.Code != http.StatusCreated {
		t.Errorf("365 days rejected: %d %s", rr.Code, rr.Body)
	}
	// Unknown JSON fields are rejected rather than silently ignored.
	body = valid()
	body["customerId"] = 7
	if rr := f.request("POST", "/api/v1/openbanking/consents", jwtC, body); rr.Code != http.StatusBadRequest {
		t.Errorf("unknown field accepted: %d", rr.Code)
	}
}

func TestRecipientRegistrationIsAdminOnly(t *testing.T) {
	f := newFixture(t)
	f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(customerID), map[string]any{"name": "x"}, http.StatusForbidden)
	f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": " "}, http.StatusBadRequest)
	out := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Cert App", "mtlsSubject": "cert-app", "mtlsCertificateSha256": certHex}, http.StatusCreated)
	if _, has := out["clientSecret"]; has {
		t.Fatal("mTLS-only recipient was issued a secret")
	}
	f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Dup", "mtlsSubject": "cert-app", "mtlsCertificateSha256": certHex}, http.StatusConflict)
	for _, bad := range []map[string]any{
		{"name": "x", "mtlsSubject": "s"},
		{"name": "x", "mtlsCertificateSha256": certHex},
		{"name": "x", "mtlsSubject": "s", "mtlsCertificateSha256": "zz"},
		{"name": "x", "mtlsSubject": "s", "mtlsCertificateSha256": certHex[:60]},
	} {
		f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), bad, http.StatusBadRequest)
	}
	f.do("GET", "/api/v1/openbanking/recipients", "", nil, http.StatusUnauthorized)
	listed := f.do("GET", "/api/v1/openbanking/recipients", f.customerJWT(customerID), nil, http.StatusOK)["recipients"].([]any)
	if len(listed) != len(f.repo.recipients) {
		t.Fatalf("listed %d of %d recipients", len(listed), len(f.repo.recipients))
	}
	for _, item := range listed {
		if fields := item.(map[string]any); len(fields) != 2 || fields["clientId"] == nil || fields["name"] == nil {
			t.Fatalf("recipient shows more than its id and name: %v", fields)
		}
	}
	for _, r := range f.repo.recipients {
		if r.SecretHash != "" && strings.Contains(r.SecretHash, f.secret) {
			t.Fatal("secret stored in clear")
		}
	}
}

func TestTokenEndpoint(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 3600)
	form := func(mutate func(url.Values)) url.Values {
		v := url.Values{"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {id}}
		mutate(v)
		return v
	}
	for name, tc := range map[string]struct {
		mutate func(url.Values)
		want   int
	}{
		"wrong secret":    {func(v url.Values) { v.Set("client_secret", "nope") }, http.StatusUnauthorized},
		"unknown client":  {func(v url.Values) { v.Set("client_id", "rcp_none") }, http.StatusUnauthorized},
		"no secret":       {func(v url.Values) { v.Del("client_secret") }, http.StatusUnauthorized},
		"bad grant":       {func(v url.Values) { v.Set("grant_type", "password") }, http.StatusBadRequest},
		"unknown consent": {func(v url.Values) { v.Set("consent_id", "00000000-0000-0000-0000-000000000000") }, http.StatusBadRequest},
		"no consent":      {func(v url.Values) { v.Del("consent_id") }, http.StatusBadRequest},
		"valid":           {func(url.Values) {}, http.StatusOK},
	} {
		if rr := f.request("POST", "/cds-au/v1/token", "", form(tc.mutate)); rr.Code != tc.want {
			t.Errorf("%s: status %d, want %d: %s", name, rr.Code, tc.want, rr.Body)
		}
	}
	// A different recipient cannot obtain a token for this consent.
	other := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Other"}, http.StatusCreated)
	rr := f.request("POST", "/cds-au/v1/token", "", url.Values{"grant_type": {"client_credentials"}, "client_id": {other["clientId"].(string)}, "client_secret": {other["clientSecret"].(string)}, "consent_id": {id}})
	if rr.Code != http.StatusBadRequest {
		t.Errorf("foreign consent: %d", rr.Code)
	}
	// HTTP Basic works too.
	req := httptest.NewRequest("POST", "/cds-au/v1/token", strings.NewReader(url.Values{"grant_type": {"client_credentials"}, "consent_id": {id}}.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth(f.clientID, f.secret)
	rec := httptest.NewRecorder()
	f.h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Errorf("basic auth: %d %s", rec.Code, rec.Body)
	}
	var tok tokenResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &tok)
	if tok.ExpiresIn != 300 || tok.TokenType != "Bearer" || tok.ConsentID != id || tok.Scope != domain.ScopeAccountsBasicRead+" "+domain.ScopeTransactionsRead {
		t.Errorf("token response %+v", tok)
	}
}

var (
	certDER = []byte("synthetic-client-certificate-der")
	certHex = func() string { sum := sha256.Sum256(certDER); return hex.EncodeToString(sum[:]) }()
)

func clientCert(cn string, der []byte) *x509.Certificate {
	return &x509.Certificate{Subject: pkix.Name{CommonName: cn}, Raw: der}
}

func TestMTLSRecipientIsPinnedAndTokensAreCertBound(t *testing.T) {
	f := newFixture(t)
	out := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Cert App", "mtlsSubject": "cert-app", "mtlsCertificateSha256": certHex}, http.StatusCreated)
	rcpt := out["clientId"].(string)
	consentID := f.do("POST", "/api/v1/openbanking/consents", f.customerJWT(customerID), map[string]any{
		"recipientClientId": rcpt, "scopes": bothScopes, "accountIds": []int64{1}, "sharingDuration": 3600}, http.StatusCreated)["id"].(string)

	withCert := func(req *http.Request, cert *x509.Certificate, verified bool) {
		req.TLS = &tls.ConnectionState{PeerCertificates: []*x509.Certificate{cert}}
		if verified {
			req.TLS.VerifiedChains = [][]*x509.Certificate{{cert}}
		}
	}
	post := func(cert *x509.Certificate, verified bool) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", "/cds-au/v1/token", strings.NewReader(url.Values{"grant_type": {"client_credentials"}, "consent_id": {consentID}}.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		withCert(req, cert, verified)
		rr := httptest.NewRecorder()
		f.h.ServeHTTP(rr, req)
		return rr
	}
	if got := post(clientCert("cert-app", []byte("another-certificate-same-subject")), true); got.Code != http.StatusUnauthorized {
		t.Errorf("right subject, unpinned certificate: %d", got.Code)
	}
	if got := post(clientCert("cert-app", certDER), false); got.Code != http.StatusUnauthorized {
		t.Errorf("unverified certificate accepted: %d", got.Code)
	}
	if got := post(clientCert("someone-else", certDER), true); got.Code != http.StatusUnauthorized {
		t.Errorf("unregistered certificate accepted: %d", got.Code)
	}
	rr := post(clientCert("cert-app", certDER), true)
	if rr.Code != http.StatusOK {
		t.Fatalf("pinned certificate: %d %s", rr.Code, rr.Body)
	}
	var tok tokenResponse
	_ = json.Unmarshal(rr.Body.Bytes(), &tok)

	// The token carries cnf and works only with the same certificate on the connection.
	get := func(cert *x509.Certificate, verified bool) int {
		req := httptest.NewRequest("GET", "/cds-au/v1/banking/accounts", nil)
		req.Header.Set("Authorization", "Bearer "+tok.AccessToken)
		if cert != nil {
			withCert(req, cert, verified)
		}
		rec := httptest.NewRecorder()
		f.h.ServeHTTP(rec, req)
		return rec.Code
	}
	if got := get(clientCert("cert-app", certDER), true); got != http.StatusOK {
		t.Errorf("token with its certificate: %d", got)
	}
	if got := get(nil, false); got != http.StatusUnauthorized {
		t.Errorf("stolen token without a certificate: %d", got)
	}
	if got := get(clientCert("cert-app", []byte("other")), true); got != http.StatusUnauthorized {
		t.Errorf("stolen token with another certificate: %d", got)
	}
	// A token without cnf for a pinned recipient is refused as well.
	unbound, _ := auth.IssueRecipient(tokenSecret, rcpt, consentID, "", time.Minute, f.now)
	if rr := f.cds("/cds-au/v1/banking/accounts", unbound); rr.Code != http.StatusForbidden {
		t.Errorf("unbound token for a pinned recipient: %d", rr.Code)
	}
}

func TestScopeEnforcement(t *testing.T) {
	f := newFixture(t)
	id := f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1}, 3600)
	token := f.accessToken(id)
	if rr := f.cds("/cds-au/v1/banking/accounts", token); rr.Code != http.StatusOK {
		t.Fatalf("accounts: %d", rr.Code)
	}
	rr := f.cds("/cds-au/v1/banking/accounts/1/transactions", token)
	if rr.Code != http.StatusForbidden || errCode(t, rr) != errInsufficient {
		t.Fatalf("transactions without scope: %d %s", rr.Code, rr.Body)
	}
	for _, call := range f.bank.calls {
		if strings.HasPrefix(call, "transactions") {
			t.Fatal("bank was queried for transactions despite missing scope")
		}
	}
}

func TestAccountSelectionEnforcement(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 3600)
	token := f.accessToken(id)

	data := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts", token))
	accounts := data["data"].(map[string]any)["accounts"].([]any)
	if len(accounts) != 1 || accounts[0].(map[string]any)["accountId"] != "1" {
		t.Fatalf("accounts outside the selection are visible: %v", accounts)
	}
	for _, path := range []string{"/cds-au/v1/banking/accounts/2/transactions", "/cds-au/v1/banking/accounts/99/transactions", "/cds-au/v1/banking/accounts/abc/transactions"} {
		rr := f.cds(path, token)
		if rr.Code != http.StatusNotFound || errCode(t, rr) != errInvalidAccount {
			t.Errorf("%s: %d %s", path, rr.Code, rr.Body)
		}
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions", token); rr.Code != http.StatusOK {
		t.Errorf("selected account denied: %d %s", rr.Code, rr.Body)
	}
}

func TestExpiredConsentDenied(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 600)
	token := f.accessToken(id)
	f.now = t0.Add(250 * time.Second)
	if rr := f.cds("/cds-au/v1/banking/accounts", token); rr.Code != http.StatusOK {
		t.Fatalf("before expiry: %d", rr.Code)
	}
	f.now = t0.Add(600 * time.Second)
	// The recipient token (5 minute TTL) has itself expired by now, so refresh the
	// token clock only for the consent check: re-sign with the same claims shape.
	token, _ = auth.IssueRecipient(tokenSecret, f.clientID, id, "", 5*time.Minute, f.now)
	rr := f.cds("/cds-au/v1/banking/accounts", token)
	if rr.Code != http.StatusForbidden || errCode(t, rr) != errExpiredConsent {
		t.Fatalf("expired consent served: %d %s", rr.Code, rr.Body)
	}
	listed := f.do("GET", "/api/v1/openbanking/consents", f.customerJWT(customerID), nil, http.StatusOK)["consents"].([]any)
	if listed[0].(map[string]any)["status"] != "EXPIRED" {
		t.Fatalf("listing does not report EXPIRED: %v", listed[0])
	}
	// An expired consent cannot be revoked into REVOKED.
	if got := f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", f.customerJWT(customerID), nil, http.StatusOK); got["status"] != "EXPIRED" {
		t.Fatalf("expired consent changed: %v", got)
	}
	f.do("POST", "/cds-au/v1/token", "", url.Values{"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {id}}, http.StatusBadRequest)
}

func TestRecipientTokenValidation(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 3600)
	good := f.accessToken(id)

	other := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Other"}, http.StatusCreated)["clientId"].(string)
	stolen, _ := auth.IssueRecipient(tokenSecret, other, id, "", time.Minute, f.now)
	expired, _ := auth.IssueRecipient(tokenSecret, f.clientID, id, "", time.Minute, f.now.Add(-time.Hour))
	forged, _ := auth.IssueRecipient([]byte("another-secret-another-secret-123456"), f.clientID, id, "", time.Minute, f.now)
	unknownConsent, _ := auth.IssueRecipient(tokenSecret, f.clientID, "00000000-0000-0000-0000-000000000000", "", time.Minute, f.now)
	asCustomer := f.customerJWT(customerID)
	internal, _ := auth.MintInternal(jwtSecret, customerID, f.clientID, f.now)
	for name, tc := range map[string]struct {
		token string
		want  int
	}{
		"good": {good, 200}, "none": {"", 401}, "forged": {forged, 401}, "expired": {expired, 401},
		"customer jwt": {asCustomer, 401}, "internal jwt": {internal, 401},
		"recipient mismatch": {stolen, 403}, "unknown consent": {unknownConsent, 403},
	} {
		if rr := f.cds("/cds-au/v1/banking/accounts", tc.token); rr.Code != tc.want {
			t.Errorf("%s: status %d, want %d: %s", name, rr.Code, tc.want, rr.Body)
		}
	}
	f.repo.recipients[f.recipientID()] = withActive(f.repo.recipients[f.recipientID()], false)
	if rr := f.cds("/cds-au/v1/banking/accounts", good); rr.Code != http.StatusForbidden {
		t.Errorf("disabled recipient served: %d", rr.Code)
	}
}

func (f *fixture) recipientID() string {
	for id, r := range f.repo.recipients {
		if r.ClientID == f.clientID {
			return id
		}
	}
	f.t.Fatal("recipient missing")
	return ""
}

func withActive(r domain.Recipient, active bool) domain.Recipient { r.Active = active; return r }

func decodeEnvelope(t *testing.T, rr *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	if rr.Code != http.StatusOK {
		t.Fatalf("status %d: %s", rr.Code, rr.Body)
	}
	var out map[string]any
	if err := json.Unmarshal(rr.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestAccountsEnvelopeAndPagination(t *testing.T) {
	f := newFixture(t)
	id := f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1, 2, 3}, 3600)
	token := f.accessToken(id)

	rr := f.cds("/cds-au/v1/banking/accounts?page-size=2", token, "x-v", "1")
	if got := rr.Header().Get("x-v"); got != "1" {
		t.Errorf("x-v response header %q", got)
	}
	if ct := rr.Header().Get("Content-Type"); ct != "application/json" {
		t.Errorf("content type %q", ct)
	}
	body := decodeEnvelope(t, rr)
	accounts := body["data"].(map[string]any)["accounts"].([]any)
	if len(accounts) != 2 {
		t.Fatalf("page 1 has %d accounts", len(accounts))
	}
	first := accounts[0].(map[string]any)
	want := map[string]any{"accountId": "1", "maskedNumber": "xxxx1111", "productCategory": "TRANS_AND_SAVINGS_ACCOUNTS", "openStatus": "OPEN", "displayName": "Checking 1111", "isOwned": true, "creationDate": "2026-01-02"}
	for k, v := range want {
		if first[k] != v {
			t.Errorf("account %s = %v, want %v", k, first[k], v)
		}
	}
	if _, leaks := first["userId"]; leaks {
		t.Error("userId leaked")
	}
	if _, leaks := first["balance"]; leaks || first["currentBalance"] != nil {
		t.Error("balance shared on the basic account list")
	}
	if secondAccount := accounts[1].(map[string]any); secondAccount["displayName"] != "Savings 2222" || secondAccount["displayName"] == first["displayName"] {
		t.Errorf("savings display name %v", secondAccount["displayName"])
	}
	links := body["links"].(map[string]any)
	if links["self"] != "https://bank.test/cds-au/v1/banking/accounts?page=1&page-size=2" ||
		links["next"] != "https://bank.test/cds-au/v1/banking/accounts?page=2&page-size=2" ||
		links["last"] != "https://bank.test/cds-au/v1/banking/accounts?page=2&page-size=2" ||
		links["first"] != links["self"] {
		t.Errorf("links %v", links)
	}
	if _, has := links["prev"]; has {
		t.Error("prev on first page")
	}
	if m := body["meta"].(map[string]any); m["totalRecords"].(float64) != 3 || m["totalPages"].(float64) != 2 {
		t.Errorf("meta %v", m)
	}

	second := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts?page=2&page-size=2", token))
	accounts = second["data"].(map[string]any)["accounts"].([]any)
	if len(accounts) != 1 || accounts[0].(map[string]any)["openStatus"] != "CLOSED" || accounts[0].(map[string]any)["productCategory"] != "CRED_AND_CHRG_CARDS" {
		t.Errorf("page 2 %v", accounts)
	}
	l2 := second["links"].(map[string]any)
	if _, has := l2["next"]; has || l2["prev"] == nil {
		t.Errorf("page 2 links %v", l2)
	}

	for path, want := range map[string]int{
		"?page=0": 400, "?page=x": 400, "?page-size=0": 400, "?page-size=1001": 400, "?page=3&page-size=2": 422, "?page-size=1000": 200,
	} {
		if rr := f.cds("/cds-au/v1/banking/accounts"+path, token); rr.Code != want {
			t.Errorf("%s: %d, want %d", path, rr.Code, want)
		}
	}
}

func TestVersionNegotiation(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1}, 3600))
	for name, tc := range map[string]struct {
		headers []string
		want    int
		code    string
	}{
		"absent defaults to v1": {nil, 200, ""},
		"v1":                    {[]string{"x-v", "1"}, 200, ""},
		"v2":                    {[]string{"x-v", "2"}, 406, errUnsupportedVer},
		"min-v 2":               {[]string{"x-min-v", "2"}, 406, errUnsupportedVer},
		"v non numeric":         {[]string{"x-v", "latest"}, 400, errInvalidVersion},
		"v zero":                {[]string{"x-v", "0"}, 400, errInvalidVersion},
		"min-v 1":               {[]string{"x-v", "1", "x-min-v", "1"}, 200, ""},
	} {
		rr := f.cds("/cds-au/v1/banking/accounts", token, tc.headers...)
		if rr.Code != tc.want {
			t.Errorf("%s: %d, want %d", name, rr.Code, tc.want)
		}
		if tc.code != "" && errCode(t, rr) != tc.code {
			t.Errorf("%s: code %s", name, errCode(t, rr))
		}
	}
}

// Every status the feed publishes must be in the contract's BankingTransaction.status enum.
func TestCDRStatusesAreInTheContract(t *testing.T) {
	for _, upstream := range []string{"", "COMPLETED", "PENDING", "HELD"} {
		status, ok := cdsStatus(upstream)
		if !ok || !BankingTransactionStatus(status).Valid() {
			t.Errorf("upstream %q maps to %q, which the contract does not allow", upstream, status)
		}
	}
}

func TestCDRStatusKeepsPendingAndDropsUnposted(t *testing.T) {
	f := newFixture(t)
	from := int64(2)
	f.bank.txs[2] = append(f.bank.txs[2],
		bank.Transaction{ID: 8, FromAccountID: &from, Amount: json.Number("10"), Type: "WITHDRAWAL", Status: "PENDING", CreatedAt: "2026-06-01T09:00:00", Description: "Card hold"},
		bank.Transaction{ID: 9, FromAccountID: &from, Amount: json.Number("4"), Type: "WITHDRAWAL", Status: "HELD", CreatedAt: "2026-06-01T09:05:00"},
		bank.Transaction{ID: 10, FromAccountID: &from, Amount: json.Number("99"), Type: "TRANSFER", Status: "FAILED", CreatedAt: "2026-06-01T09:10:00"},
		bank.Transaction{ID: 11, FromAccountID: &from, Amount: json.Number("3"), Type: "TRANSFER", Status: "CANCELLED", CreatedAt: "2026-06-01T09:15:00"},
	)
	id := f.consent(bothScopes, []int64{2}, 3600)
	body := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/2/transactions", f.accessToken(id)))
	txs := body["data"].(map[string]any)["transactions"].([]any)
	got := map[string]string{}
	for _, item := range txs {
		tx := item.(map[string]any)
		got[tx["transactionId"].(string)] = tx["status"].(string)
	}
	if got["7"] != "POSTED" || got["8"] != "PENDING" || got["9"] != "PENDING" {
		t.Fatalf("statuses %v", got)
	}
	if _, failed := got["10"]; failed {
		t.Fatal("a failed transaction was published as posted")
	}
	if _, cancelled := got["11"]; cancelled {
		t.Fatal("a cancelled transaction was published")
	}
}

func TestTransactionsEnvelopeAndPagination(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1, 2}, 3600)
	token := f.accessToken(id)

	body := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/1/transactions?page-size=2", token))
	txs := body["data"].(map[string]any)["transactions"].([]any)
	if len(txs) != 2 {
		t.Fatalf("%d transactions", len(txs))
	}
	tx := txs[0].(map[string]any)
	for k, v := range map[string]any{
		"accountId": "1", "transactionId": "100", "type": "TRANSFER_OUTGOING", "status": "POSTED", "amount": "-12.50",
		"postingDateTime": "2026-06-01T10:00:00Z", "valueDateTime": "2026-06-01T10:00:00Z", "description": "Rent", "isDetailAvailable": true,
	} {
		if tx[k] != v {
			t.Errorf("transaction %s = %v, want %v", k, tx[k], v)
		}
	}
	if _, leaks := tx["userId"]; leaks {
		t.Error("userId leaked")
	}
	if m := body["meta"].(map[string]any); m["totalRecords"].(float64) != 5 || m["totalPages"].(float64) != 3 {
		t.Errorf("meta %v", m)
	}
	links := body["links"].(map[string]any)
	if links["next"] != "https://bank.test/cds-au/v1/banking/accounts/1/transactions?page=2&page-size=2" || links["last"] == nil {
		t.Errorf("links %v", links)
	}
	last := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/1/transactions?page=3&page-size=2", token))
	if n := len(last["data"].(map[string]any)["transactions"].([]any)); n != 1 {
		t.Errorf("last page has %d", n)
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions?page=4&page-size=2", token); rr.Code != http.StatusUnprocessableEntity {
		t.Errorf("page past the end: %d", rr.Code)
	}

	// A credit is positive and an empty result is a valid first page.
	dep := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/2/transactions", token))["data"].(map[string]any)["transactions"].([]any)[0].(map[string]any)
	if dep["amount"] != "300.00" || dep["type"] != "OTHER" || dep["status"] != "POSTED" {
		t.Errorf("deposit %v", dep)
	}

	for path, want := range map[string]int{
		"?oldest-time=yesterday": 400, "?newest-time=2026-13-01": 400,
		"?oldest-time=2026-06-02T00:00:00Z&newest-time=2026-06-01T00:00:00Z": 400,
		"?oldest-time=2026-05-01T00:00:00Z&newest-time=2026-06-01T00:00:00Z": 200,
	} {
		if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions"+path, token); rr.Code != want {
			t.Errorf("%s: %d, want %d: %s", path, rr.Code, want, rr.Body)
		}
	}

	f.bank.err = bank.ErrUpstream
	rr := f.cds("/cds-au/v1/banking/accounts/1/transactions", token)
	if rr.Code != http.StatusServiceUnavailable || errCode(t, rr) != errUnavailable || strings.Contains(rr.Body.String(), "banking service") {
		t.Errorf("upstream failure: %d %s", rr.Code, rr.Body)
	}
}

func TestEmptyAccountPageIsValid(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{3}, 3600)
	f.bank.txs[3] = nil
	token := f.accessToken(id)
	body := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/3/transactions", token))
	if txs := body["data"].(map[string]any)["transactions"].([]any); len(txs) != 0 {
		t.Fatalf("%v", txs)
	}
	if m := body["meta"].(map[string]any); m["totalRecords"].(float64) != 0 || m["totalPages"].(float64) != 0 {
		t.Errorf("meta %v", m)
	}
	if l := body["links"].(map[string]any); l["next"] != nil || l["first"] != nil {
		t.Errorf("links %v", l)
	}
}

func TestDataAccessAudit(t *testing.T) {
	f := newFixture(t)
	id := f.consent(bothScopes, []int64{1}, 3600)
	token := f.accessToken(id)

	f.cds("/cds-au/v1/banking/accounts", token)
	f.cds("/cds-au/v1/banking/accounts/1/transactions", token)
	f.cds("/cds-au/v1/banking/accounts/2/transactions", token) // outside selection
	f.cds("/cds-au/v1/banking/accounts", "")                   // no identity: nothing to attribute

	entries := f.repo.entries()
	if len(entries) != 3 {
		t.Fatalf("%d audit rows, want 3: %+v", len(entries), entries)
	}
	if e := entries[0]; e.Outcome != domain.OutcomeGranted || e.StatusCode != 200 || e.ConsentID != id || e.CustomerID != customerID || e.Endpoint != "/cds-au/v1/banking/accounts" || e.AccountID != nil {
		t.Errorf("accounts row %+v", e)
	}
	if e := entries[1]; e.AccountID == nil || *e.AccountID != 1 || e.Outcome != domain.OutcomeGranted {
		t.Errorf("transactions row %+v", e)
	}
	if e := entries[2]; e.Outcome != domain.OutcomeDenied || e.StatusCode != 404 || e.AccountID == nil || *e.AccountID != 2 {
		t.Errorf("denied row %+v", e)
	}

	// Revoked access is also recorded.
	f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", f.customerJWT(customerID), nil, http.StatusOK)
	f.cds("/cds-au/v1/banking/accounts", token)
	if e := f.repo.entries()[3]; e.Outcome != domain.OutcomeDenied || e.StatusCode != 403 {
		t.Errorf("revoked row %+v", e)
	}

	// The customer can read the audit of their consent, newest first; others cannot.
	log := f.do("GET", "/api/v1/openbanking/consents/"+id+"/data-access", f.customerJWT(customerID), nil, http.StatusOK)["accesses"].([]any)
	if len(log) != 4 || log[0].(map[string]any)["outcome"] != "DENIED" {
		t.Errorf("customer audit view %v", log)
	}
	if other := f.do("GET", "/api/v1/openbanking/consents/"+id+"/data-access", f.customerJWT(7), nil, http.StatusOK)["accesses"].([]any); len(other) != 0 {
		t.Error("another customer reads the audit")
	}
}

func TestAuditFailureWithholdsData(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent(bothScopes, []int64{1}, 3600))
	f.repo.failAudit = true
	rr := f.cds("/cds-au/v1/banking/accounts", token)
	if rr.Code != http.StatusInternalServerError || strings.Contains(rr.Body.String(), "accountId") {
		t.Fatalf("data returned without an audit row: %d %s", rr.Code, rr.Body)
	}
}

func TestRecipientIsActorOnBankCalls(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent(bothScopes, []int64{1}, 3600))
	f.bank.calls = nil
	f.cds("/cds-au/v1/banking/accounts/1/transactions", token)
	if len(f.bank.calls) != 1 || f.bank.calls[0] != "transactions:"+f.clientID {
		t.Fatalf("calls %v", f.bank.calls)
	}
}

func TestLinksAreRelativeWithoutPublicURL(t *testing.T) {
	f := newFixture(t)
	f.server.Config.PublicURL = ""
	token := f.accessToken(f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1, 2, 3}, 3600))
	req := httptest.NewRequest("GET", "/cds-au/v1/banking/accounts?page-size=2", nil)
	req.Host = "evil.example"
	req.Header.Set("Authorization", "Bearer "+token)
	rr := httptest.NewRecorder()
	f.h.ServeHTTP(rr, req)
	links := decodeEnvelope(t, rr)["links"].(map[string]any)
	if links["self"] != "/cds-au/v1/banking/accounts?page=1&page-size=2" || links["next"] != "/cds-au/v1/banking/accounts?page=2&page-size=2" {
		t.Errorf("links %v", links)
	}
	if strings.Contains(rr.Body.String(), "evil.example") {
		t.Error("Host header echoed")
	}
}

func TestInteractionIDIsEchoedOrGenerated(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent(bothScopes, []int64{1}, 3600))
	const id = "6f1d5c8e-1c0b-4f64-9d1e-0a7b7f0a1b2c"
	for name, tc := range map[string]struct {
		path, token string
		headers     []string
	}{
		"success":         {"/cds-au/v1/banking/accounts", token, []string{"x-fapi-interaction-id", id}},
		"denied":          {"/cds-au/v1/banking/accounts/2/transactions", token, []string{"x-fapi-interaction-id", id}},
		"unauthenticated": {"/cds-au/v1/banking/accounts", "", []string{"x-fapi-interaction-id", id}},
		"bad version":     {"/cds-au/v1/banking/accounts", token, []string{"x-fapi-interaction-id", id, "x-v", "9"}},
	} {
		if got := f.cds(tc.path, tc.token, tc.headers...).Header().Get("x-fapi-interaction-id"); got != id {
			t.Errorf("%s: echoed %q", name, got)
		}
	}
	generated := f.cds("/cds-au/v1/banking/accounts", token).Header().Get("x-fapi-interaction-id")
	if !domain.ValidID(generated) || generated == id {
		t.Errorf("generated %q", generated)
	}
	if bad := f.cds("/cds-au/v1/banking/accounts", token, "x-fapi-interaction-id", "not-a-uuid").Header().Get("x-fapi-interaction-id"); bad == "not-a-uuid" || !domain.ValidID(bad) {
		t.Errorf("invalid id echoed: %q", bad)
	}
}

func TestLargePageSizeAndPageBounds(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent(bothScopes, []int64{1}, 3600))
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions?page-size=1000", token); rr.Code != http.StatusOK {
		t.Fatalf("page-size 1000: %d %s", rr.Code, rr.Body)
	}
	if !f.bank.hadDeadline {
		t.Error("bank call has no deadline")
	}
	if f.bank.lastQuery.Offset != 0 || f.bank.lastQuery.Limit != 1000 {
		t.Errorf("query %+v", f.bank.lastQuery)
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions?page=3&page-size=2", token); rr.Code != http.StatusOK || f.bank.lastQuery.Offset != 4 || f.bank.lastQuery.Limit != 2 {
		t.Errorf("page 3: %d %+v", rr.Code, f.bank.lastQuery)
	}
	for _, path := range []string{"?page=2147483647&page-size=1000", "?page=2147483647&page-size=2", "?page=9223372036854775807&page-size=1000"} {
		before := len(f.bank.calls)
		if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions"+path, token); rr.Code != http.StatusUnprocessableEntity || errCode(t, rr) != errInvalidPage {
			t.Errorf("%s: %d %s", path, rr.Code, rr.Body)
		}
		if len(f.bank.calls) != before {
			t.Errorf("%s reached the bank", path)
		}
	}
}

func TestBalancesRequireTheirOwnScope(t *testing.T) {
	f := newFixture(t)
	asOf := time.Date(2026, 6, 1, 3, 4, 5, 0, time.UTC)
	f.bank.balances = map[int64]bank.Balance{
		1: {Currency: "AUD", Posted: "100.00", Held: "20.00", Available: "80.00", AsOf: asOf},
		2: {Currency: "AUD", Posted: "5.00", Held: "0.00", Available: "5.00", AsOf: asOf},
	}
	basic := f.accessToken(f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1, 2}, 3600))
	if rr := f.cds("/cds-au/v1/banking/accounts/balances", basic); rr.Code != http.StatusForbidden || errCode(t, rr) != errInsufficient {
		t.Fatalf("without scope: %d %s", rr.Code, rr.Body)
	}
	for _, call := range f.bank.calls {
		if strings.HasPrefix(call, "balance") {
			t.Fatal("balance read without the scope")
		}
	}
	token := f.accessToken(f.consent([]string{domain.ScopeAccountsBasicRead, domain.ScopeAccountsBalancesRead}, []int64{1, 2}, 3600))
	body := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/balances?page-size=1", token, "x-v", "1"))
	balances := body["data"].(map[string]any)["balances"].([]any)
	if len(balances) != 1 {
		t.Fatalf("%v", balances)
	}
	got := balances[0].(map[string]any)
	if got["accountId"] != "1" || got["currentBalance"] != "100.00" || got["availableBalance"] != "80.00" || got["heldAmount"] != "20.00" || got["currency"] != "AUD" || got["asOf"] != "2026-06-01T03:04:05Z" {
		t.Fatalf("%v", got)
	}
	if body["meta"].(map[string]any)["totalRecords"].(float64) != 2 {
		t.Fatalf("meta %v", body["meta"])
	}
	one := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/2/balance", token))
	data := one["data"].(map[string]any)
	if data["accountId"] != "2" || data["availableBalance"] != "5.00" || data["currentBalance"] != "5.00" {
		t.Fatalf("%v", data)
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/3/balance", token); rr.Code != http.StatusNotFound {
		t.Fatalf("account outside the consent: %d %s", rr.Code, rr.Body)
	}
	f.bank.balanceErr = bank.ErrUpstream
	if rr := f.cds("/cds-au/v1/banking/accounts/1/balance", token); rr.Code != http.StatusServiceUnavailable {
		t.Fatalf("upstream: %d %s", rr.Code, rr.Body)
	}
	f.bank.balanceErr = bank.ErrNotFound
	if rr := f.cds("/cds-au/v1/banking/accounts/1/balance", token); rr.Code != http.StatusNotFound || errCode(t, rr) != errInvalidAccount {
		t.Fatalf("account gone at the bank: %d %s", rr.Code, rr.Body)
	}
}

func TestTransactionDetailIsASharedMovementOnThatAccount(t *testing.T) {
	f := newFixture(t)
	basic := f.accessToken(f.consent([]string{domain.ScopeAccountsBasicRead}, []int64{1}, 3600))
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions/100", basic); rr.Code != http.StatusForbidden {
		t.Fatalf("without transactions scope: %d", rr.Code)
	}
	token := f.accessToken(f.consent(bothScopes, []int64{1}, 3600))
	body := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/1/transactions/100", token))
	data := body["data"].(map[string]any)
	if data["transactionId"] != "100" || data["amount"] != "-12.50" || data["isDetailAvailable"] != true || data["status"] != "POSTED" {
		t.Fatalf("%v", data)
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/2/transactions/100", token); rr.Code != http.StatusNotFound {
		t.Fatalf("other account: %d %s", rr.Code, rr.Body)
	}
	pending := f.bank.txs[1][0]
	pending.ID = 50
	pending.Status = "PENDING"
	f.bank.txs[1] = append(f.bank.txs[1], pending)
	// The list shares a pending movement as PENDING, so its detail is readable too.
	pendingBody := decodeEnvelope(t, f.cds("/cds-au/v1/banking/accounts/1/transactions/50", token))
	if got := pendingBody["data"].(map[string]any)["status"]; got != "PENDING" {
		t.Fatalf("pending: %v", pendingBody)
	}
	for id, status := range map[int64]string{51: "FAILED", 52: "CANCELLED"} {
		unposted := f.bank.txs[1][0]
		unposted.ID = id
		unposted.Status = status
		f.bank.txs[1] = append(f.bank.txs[1], unposted)
		if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions/"+strconv.FormatInt(id, 10), token); rr.Code != http.StatusNotFound {
			t.Fatalf("%s: %d %s", status, rr.Code, rr.Body)
		}
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions/999", token); rr.Code != http.StatusNotFound {
		t.Fatalf("missing: %d", rr.Code)
	}
	f.bank.err = bank.ErrUpstream
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions/100", token); rr.Code != http.StatusServiceUnavailable {
		t.Fatalf("upstream: %d", rr.Code)
	}
}

// A consent that covers both accounts must not let a recipient read a movement of
// account 1 through account 2's path: transaction 100 debits account 1 only.
func TestTransactionDetailOnAnotherConsentedAccountIsNotFound(t *testing.T) {
	f := newFixture(t)
	token := f.accessToken(f.consent(bothScopes, []int64{1, 2}, 3600))
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions/100", token); rr.Code != http.StatusOK {
		t.Fatalf("own account: %d %s", rr.Code, rr.Body)
	}
	rr := f.cds("/cds-au/v1/banking/accounts/2/transactions/100", token)
	if rr.Code != http.StatusNotFound || errCode(t, rr) != errInvalidAccount {
		t.Fatalf("transaction of account 1 read through account 2: %d %s", rr.Code, rr.Body)
	}
	if strings.Contains(rr.Body.String(), "12.50") {
		t.Fatalf("response leaked the transaction: %s", rr.Body)
	}
}

func TestAccountDisplayNameIsNeverEmpty(t *testing.T) {
	for _, tc := range []struct {
		account bank.Account
		want    string
	}{
		{bank.Account{ID: 1, AccountType: "CHECKING", AccountNumber: "ACC0000001111"}, "Checking 1111"},
		{bank.Account{ID: 2, AccountType: "SAVINGS"}, "Savings account"},
		{bank.Account{ID: 3, AccountNumber: "ACC0000003333"}, "3333"},
		{bank.Account{ID: 4}, "Account"},
		{bank.Account{ID: 5, AccountNumber: "12"}, "Account"},
	} {
		if got := toCDSAccount(tc.account).DisplayName; got != tc.want {
			t.Errorf("account %d: displayName %q, want %q", tc.account.ID, got, tc.want)
		}
	}
}

func TestAmountFormatting(t *testing.T) {
	from := int64(1)
	for _, tc := range []struct {
		amount string
		debit  bool
		want   string
	}{
		{"1.0E7", true, "-10000000.00"}, {"1.0E7", false, "10000000.00"}, {"12.5", true, "-12.50"}, {"0.1", false, "0.10"},
		{"300", false, "300.00"}, {"-7.256", true, "-7.26"}, {"0", true, "0.00"}, {"1E-2", true, "-0.01"},
	} {
		tx := bank.Transaction{ID: 1, Amount: json.Number(tc.amount), Type: "TRANSFER", CreatedAt: "2026-06-01T10:00:00"}
		if tc.debit {
			tx.FromAccountID = &from
		}
		got, err := toCDSTransaction(1, tx)
		if err != nil || got.Amount != tc.want {
			t.Errorf("%s debit=%v: %q %v, want %s", tc.amount, tc.debit, got.Amount, err, tc.want)
		}
	}
	if _, err := toCDSTransaction(1, bank.Transaction{Amount: "NaN"}); err == nil {
		t.Error("invalid amount accepted")
	}
}

func TestCrossCurrencyCreditUsesTheConvertedAmount(t *testing.T) {
	from, to := int64(1), int64(2)
	tx := bank.Transaction{
		ID: 9, FromAccountID: &from, ToAccountID: &to, Amount: "100.00", Type: "TRANSFER",
		Description: "Holiday", CreatedAt: "2026-06-01T10:00:00",
		FxQuoteID: "6b1e0c2a-1111-2222-3333-444444444444", FxRate: "1.50",
		FxSourceCurrency: "AUD", FxTargetCurrency: "USD", FxConvertedAmount: "150.00",
	}
	debit, err := toCDSTransaction(1, tx)
	if err != nil || debit.Amount != "-100.00" || debit.Currency != "AUD" || debit.Reference != tx.FxQuoteID || debit.FxRate != "1.50" || debit.Type != "TRANSFER_OUTGOING" {
		t.Fatalf("debit %+v %v", debit, err)
	}
	credit, err := toCDSTransaction(2, tx)
	if err != nil || credit.Amount != "150.00" || credit.Currency != "USD" || credit.Type != "TRANSFER_INCOMING" || credit.FxSourceCurrency != "AUD" || credit.FxTargetCurrency != "USD" {
		t.Fatalf("credit %+v %v", credit, err)
	}
	broken := tx
	broken.FxConvertedAmount = ""
	if _, err := toCDSTransaction(2, broken); err == nil {
		t.Fatal("credit without a converted amount")
	}
}

func TestNonUUIDIdentifiersAreNotFound(t *testing.T) {
	f := newFixture(t)
	jwtC := f.customerJWT(customerID)
	f.do("POST", "/api/v1/openbanking/consents/not-a-uuid/revoke", jwtC, nil, http.StatusNotFound)
	if accesses := f.do("GET", "/api/v1/openbanking/consents/not-a-uuid/data-access", jwtC, nil, http.StatusOK)["accesses"].([]any); len(accesses) != 0 {
		t.Error("audit rows for a non-uuid")
	}
	f.do("POST", "/cds-au/v1/token", "", url.Values{"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {"x' OR '1'='1"}}, http.StatusBadRequest)
	forged, _ := auth.IssueRecipient(tokenSecret, f.clientID, "not-a-uuid", "", time.Minute, f.now)
	if rr := f.cds("/cds-au/v1/banking/accounts", forged); rr.Code != http.StatusForbidden {
		t.Errorf("%d", rr.Code)
	}
}
