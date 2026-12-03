package auditapi

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
	"github.com/golang-jwt/jwt/v5"
)

var secret = []byte("synthetic-test-signing-key-for-kyc-audit")

type fakeSource struct {
	events []audit.Event
	report audit.Report
	err    error
	asked  [3]string
	limit  int

	verifies int
}

func (f *fakeSource) Audit(_ context.Context, subjectType, subjectID string, limit int) ([]audit.Event, error) {
	f.asked, f.limit = [3]string{subjectType, subjectID}, limit
	return f.events, f.err
}

func (f *fakeSource) VerifyAudit(context.Context) (audit.Report, error) {
	f.verifies++
	return f.report, f.err
}

func TestVerifyIsRateLimitedByTheCache(t *testing.T) {
	source := &fakeSource{report: audit.Report{OK: true, Checked: 1}}
	mux := http.NewServeMux()
	Handler{Source: source, Secret: secret, Operators: map[int64]bool{8: true}, Verify: audit.NewCache(time.Hour)}.Register(mux)
	for range 3 {
		if got := do(mux, "/api/v1/operations/kyc/audit/verify", bearer(t, "8")).Code; got != 200 {
			t.Fatal(got)
		}
	}
	if source.verifies != 1 {
		t.Fatalf("%d full verifications for 3 requests", source.verifies)
	}
}

func bearer(t *testing.T, user string) string {
	t.Helper()
	raw, err := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": user, "exp": time.Now().Add(time.Hour).Unix()}).SignedString(secret)
	if err != nil {
		t.Fatal(err)
	}
	return "Bearer " + raw
}

func do(h http.Handler, path, auth string) *httptest.ResponseRecorder {
	request := httptest.NewRequest(http.MethodGet, path, nil)
	if auth != "" {
		request.Header.Set("Authorization", auth)
	}
	response := httptest.NewRecorder()
	h.ServeHTTP(response, request)
	return response
}

func routes(source Source) *http.ServeMux {
	mux := http.NewServeMux()
	Handler{Source: source, Secret: secret, Operators: map[int64]bool{8: true}}.Register(mux)
	return mux
}

func TestOperatorAllowlistProtectsAuditRoutes(t *testing.T) {
	mux := routes(&fakeSource{report: audit.Report{OK: true}})
	for _, path := range []string{"/api/v1/operations/kyc/audit/verify", "/api/v1/operations/kyc/audit/events?subjectType=kyc_case&subjectId=1"} {
		if got := do(mux, path, "").Code; got != 401 {
			t.Errorf("%s without token: %d", path, got)
		}
		if got := do(mux, path, "Bearer nope").Code; got != 401 {
			t.Errorf("%s bad token: %d", path, got)
		}
		if got := do(mux, path, bearer(t, "9")).Code; got != 403 {
			t.Errorf("%s non-operator: %d", path, got)
		}
		if got := do(mux, path, bearer(t, "8")).Code; got != 200 {
			t.Errorf("%s operator: %d", path, got)
		}
	}
}

func TestVerifyReportsBrokenLink(t *testing.T) {
	source := &fakeSource{report: audit.Report{OK: false, Checked: 2, FirstBrokenSeq: 3, Reason: "modified"}}
	response := do(routes(source), "/api/v1/operations/kyc/audit/verify", bearer(t, "8"))
	if response.Code != 409 {
		t.Fatalf("broken chain status %d", response.Code)
	}
	var report audit.Report
	if err := json.Unmarshal(response.Body.Bytes(), &report); err != nil || report.FirstBrokenSeq != 3 {
		t.Fatalf("%+v %v", report, err)
	}
	source.err = errors.New("db down")
	if got := do(routes(source), "/api/v1/operations/kyc/audit/verify", bearer(t, "8")).Code; got != 500 {
		t.Fatalf("verify error status %d", got)
	}
}

func TestEventsQueryValidation(t *testing.T) {
	source := &fakeSource{events: []audit.Event{{Seq: 1, Action: "kyc.decision.recorded"}}}
	mux := routes(source)
	auth := bearer(t, "8")
	for _, path := range []string{
		"/api/v1/operations/kyc/audit/events",
		"/api/v1/operations/kyc/audit/events?subjectType=kyc_case",
		"/api/v1/operations/kyc/audit/events?subjectType=a&subjectId=b&limit=0",
		"/api/v1/operations/kyc/audit/events?subjectType=a&subjectId=b&limit=x",
	} {
		if got := do(mux, path, auth).Code; got != 400 {
			t.Errorf("%s: %d", path, got)
		}
	}
	response := do(mux, "/api/v1/operations/kyc/audit/events?subjectType=kyc_case&subjectId=abc&limit=5", auth)
	if response.Code != 200 || source.asked[0] != "kyc_case" || source.asked[1] != "abc" || source.limit != 5 {
		t.Fatalf("%d %v %d", response.Code, source.asked, source.limit)
	}
	source.err = errors.New("db down")
	if got := do(mux, "/api/v1/operations/kyc/audit/events?subjectType=a&subjectId=b", auth).Code; got != 500 {
		t.Fatalf("list error status %d", got)
	}
}

// Generated parameter binding runs before the operator middleware, so a query the
// binder rejects must still be answered 401/403 for callers who are not operators.
func TestBadQueryNeverLeaksPastAuthentication(t *testing.T) {
	mux := routes(&fakeSource{})
	const missing = "/api/v1/operations/kyc/audit/events"
	if got := do(mux, missing, "").Code; got != 401 {
		t.Errorf("anonymous with missing params: %d", got)
	}
	if got := do(mux, missing, bearer(t, "9")).Code; got != 403 {
		t.Errorf("non-operator with missing params: %d", got)
	}
	response := do(mux, missing, bearer(t, "8"))
	if response.Code != 400 || response.Header().Get("Cache-Control") != "no-store" {
		t.Errorf("operator with missing params: %d %v", response.Code, response.Header())
	}
	var body map[string]string
	if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil || body["message"] != "subjectType and subjectId are required" {
		t.Errorf("body %q %v", response.Body.String(), err)
	}
}

func TestEmptyLimitMeansDefault(t *testing.T) {
	source := &fakeSource{}
	response := do(routes(source), "/api/v1/operations/kyc/audit/events?subjectType=a&subjectId=b&limit=", bearer(t, "8"))
	if response.Code != 200 || source.limit != 100 {
		t.Fatalf("%d limit %d", response.Code, source.limit)
	}
}
