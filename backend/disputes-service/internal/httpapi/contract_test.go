package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
)

// These tests pin the behaviours contracts/openapi/disputes.yaml documents: every
// handler response carries Cache-Control: no-store, errors are {message}, and the audit
// report and events carry verifiedAt and hashAlg.

func jsonBody(t *testing.T, response *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var body map[string]any
	if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
		t.Fatalf("body %q: %v", response.Body, err)
	}
	return body
}

func TestEveryResponseIsNoStoreAndErrorsAreMessages(t *testing.T) {
	failing := &approvalStore{}
	failing.resolveErr = errors.New("db down")
	failing.err = errors.New("db down")
	routes := approvalRoutes(failing, approval.Policy{})
	operator := signed(t, "8")
	for _, tc := range []struct {
		name, method, path, auth, body string
		want                           int
	}{
		{"unauthenticated", "GET", "/api/v1/disputes", "", "", 401},
		{"not an operator", "GET", "/api/v1/operations/disputes", signed(t, "9"), "", 403},
		{"bad page", "GET", "/api/v1/operations/disputes?page=0", operator, "", 400},
		{"queue failure", "GET", "/api/v1/operations/disputes", operator, "", 500},
		{"list failure", "GET", "/api/v1/disputes", signed(t, "7"), "", 500},
		{"read failure", "GET", "/api/v1/disputes/3", signed(t, "7"), "", 500},
		{"resolve failure", "POST", "/api/v1/operations/disputes/3/resolve", operator, `{"resolution":"ok"}`, 500},
		{"approve failure", "POST", "/api/v1/operations/disputes/3/resolution/approve", operator, "", 500},
		{"reject failure", "POST", "/api/v1/operations/disputes/3/resolution/reject", operator, "", 500},
		{"audit events failure", "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=3", operator, "", 500},
		{"audit verify failure", "GET", "/api/v1/operations/disputes/audit/verify", operator, "", 500},
		{"audit events bad limit", "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=3&limit=abc", operator, "", 400},
		{"audit events bad limit without auth", "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=3&limit=abc", "", "", 401},
		{"audit events empty limit is the default", "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=3&limit=", operator, "", 500},
	} {
		t.Run(tc.name, func(t *testing.T) {
			response := call(routes, tc.method, tc.path, tc.auth, tc.body)
			expect(t, response, tc.want)
			if got := response.Header().Get("Cache-Control"); got != "no-store" {
				t.Fatalf("Cache-Control %q", got)
			}
			if message, _ := jsonBody(t, response)["message"].(string); message == "" {
				t.Fatalf("error body %s is not {message}", response.Body)
			}
		})
	}
}

func TestFileDisputeAnswers500And502(t *testing.T) {
	customer := signed(t, "7")
	// The dispute lookup itself fails: 500.
	broken := NewWithInternal(nil, researchStore{err: errors.New("db down")}, testKey, nil, nil, 0, "").Routes()
	expect(t, call(broken, "POST", "/api/v1/disputes", customer, `{"transferId":5,"reason":"x"}`), 500)
	// No existing dispute and the transfer cannot be looked up: 502.
	unverifiable := NewWithInternal(nil, researchStore{err: sql.ErrNoRows}, testKey, nil, scriptedLookup{err: errors.New("down")}, 0, "").Routes()
	response := call(unverifiable, "POST", "/api/v1/disputes", customer, `{"transferId":5,"reason":"x"}`)
	expect(t, response, 502)
	if response.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("502 lacks Cache-Control")
	}
}

func TestAuditReportCarriesVerifiedAtAndEventsHashAlg(t *testing.T) {
	verifiedAt := time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)
	store := &approvalStore{
		report: audit.Report{OK: true, Checked: 1, VerifiedAt: verifiedAt},
		events: []audit.Event{{Seq: 1, HashAlg: audit.AlgHMACSHA256V1, Action: "dispute.resolved"}},
	}
	routes := approvalRoutes(store, approval.Policy{})
	operator := signed(t, "8")

	verify := call(routes, "GET", "/api/v1/operations/disputes/audit/verify", operator, "")
	expect(t, verify, 200)
	if got := jsonBody(t, verify)["verifiedAt"]; got != "2026-01-02T03:04:05Z" {
		t.Fatalf("verifiedAt %v in %s", got, verify.Body)
	}
	if verify.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("verify lacks Cache-Control")
	}

	store.report = audit.Report{OK: false, Checked: 1, FirstBrokenSeq: 1, Reason: "event modified", VerifiedAt: verifiedAt}
	broken := call(routes, "GET", "/api/v1/operations/disputes/audit/verify", operator, "")
	expect(t, broken, 409)
	if body := jsonBody(t, broken); body["verifiedAt"] == nil || body["ok"] != false {
		t.Fatalf("409 body %s", broken.Body)
	}

	events := call(routes, "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=3", operator, "")
	expect(t, events, 200)
	items := jsonBody(t, events)["items"].([]any)
	if len(items) != 1 || items[0].(map[string]any)["hashAlg"] != audit.AlgHMACSHA256V1 {
		t.Fatalf("events %s", events.Body)
	}
}

func TestDisputeCaseExposesAuthoritativeAmount(t *testing.T) {
	minor, currency := int64(12345), "AUD"
	store := researchStore{item: cases.Case{ID: 3, Status: "OPEN", AmountMinor: &minor, Currency: &currency}}
	routes := NewWithInternal(nil, store, testKey, nil, nil, 0, "").Routes()
	response := call(routes, "GET", "/api/v1/disputes/3", signed(t, "7"), "")
	expect(t, response, 200)
	body := jsonBody(t, response)
	if body["amountMinor"] != float64(12345) || body["currency"] != "AUD" {
		t.Fatalf("body %s", response.Body)
	}
	legacy := researchStore{item: cases.Case{ID: 4, Status: "OPEN"}}
	routes = NewWithInternal(nil, legacy, testKey, nil, nil, 0, "").Routes()
	response = call(routes, "GET", "/api/v1/disputes/4", signed(t, "7"), "")
	if strings.Contains(response.Body.String(), "amountMinor") || strings.Contains(response.Body.String(), "currency") {
		t.Fatalf("a legacy dispute reports an amount: %s", response.Body)
	}
}
