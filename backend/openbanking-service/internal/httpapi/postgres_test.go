package httpapi

import (
	"context"
	"net/http"
	"net/url"
	"os"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/store"
)

// TestPostgresEndToEnd runs the consent flow through the HTTP handlers on the real
// store, so the SQL and the enforcement are exercised together.
func TestPostgresEndToEnd(t *testing.T) {
	dsn := os.Getenv("OPENBANKING_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("OPENBANKING_TEST_DATABASE_URL is not set")
	}
	pg, err := store.Open(dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pg.Close() })
	if err := pg.Migrate(context.Background()); err != nil {
		t.Fatal(err)
	}

	f := newFixture(t)
	// Real time: the store test's expiry sweep must not see these consents as past due.
	f.now = time.Now().UTC()
	f.server.Repo = pg
	f.h = f.server.Handler()
	rec := f.do("POST", "/api/v1/openbanking/recipients", f.customerJWT(1), map[string]any{"name": "Budget App"}, http.StatusCreated)
	f.clientID, f.secret = rec["clientId"].(string), rec["clientSecret"].(string)

	id := f.consent(bothScopes, []int64{1}, 3600)
	token := f.accessToken(id)
	if rr := f.cds("/cds-au/v1/banking/accounts/1/transactions?page-size=2", token); rr.Code != http.StatusOK {
		t.Fatalf("%d %s", rr.Code, rr.Body)
	}
	if rr := f.cds("/cds-au/v1/banking/accounts/2/transactions", token); rr.Code != http.StatusNotFound {
		t.Fatalf("%d", rr.Code)
	}
	f.do("POST", "/api/v1/openbanking/consents/"+id+"/revoke", f.customerJWT(customerID), nil, http.StatusOK)
	rr := f.cds("/cds-au/v1/banking/accounts", token)
	if rr.Code != http.StatusForbidden || errCode(t, rr) != errRevokedConsent {
		t.Fatalf("%d %s", rr.Code, rr.Body)
	}
	f.do("POST", "/cds-au/v1/token", "", url.Values{"grant_type": {"client_credentials"}, "client_id": {f.clientID}, "client_secret": {f.secret}, "consent_id": {id}}, http.StatusBadRequest)

	accesses := f.do("GET", "/api/v1/openbanking/consents/"+id+"/data-access", f.customerJWT(customerID), nil, http.StatusOK)["accesses"].([]any)
	if len(accesses) != 3 {
		t.Fatalf("%d audit rows: %v", len(accesses), accesses)
	}
	wantOutcomes := []string{domain.OutcomeDenied, domain.OutcomeDenied, domain.OutcomeGranted}
	for i, a := range accesses {
		if got := a.(map[string]any)["outcome"]; got != wantOutcomes[i] {
			t.Errorf("row %d outcome %v, want %s", i, got, wantOutcomes[i])
		}
	}
}
