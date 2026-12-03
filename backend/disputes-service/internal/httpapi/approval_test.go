package httpapi

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
)

// approvalStore records how the handlers call the store.
type approvalStore struct {
	researchStore
	resolveCase     cases.Case
	resolveErr      error
	verifies        int
	requireApproval bool
	amount          *int64
	actor           audit.Actor
	report          audit.Report
	events          []audit.Event
	subject         [2]string
	limit           int
}

func (s *approvalStore) Resolve(_ context.Context, _ int64, actor audit.Actor, _ string, require bool, amount *int64) (cases.Case, error) {
	s.actor, s.requireApproval, s.amount = actor, require, amount
	return s.resolveCase, s.resolveErr
}

func (s *approvalStore) ApproveResolution(_ context.Context, _ int64, actor audit.Actor) (cases.Case, error) {
	s.actor = actor
	return s.resolveCase, s.resolveErr
}

func (s *approvalStore) RejectResolution(_ context.Context, _ int64, actor audit.Actor) (cases.Case, error) {
	s.actor = actor
	return s.resolveCase, s.resolveErr
}

func (s *approvalStore) Audit(_ context.Context, subjectType, subjectID string, limit int) ([]audit.Event, error) {
	s.subject, s.limit = [2]string{subjectType, subjectID}, limit
	return s.events, s.resolveErr
}

func (s *approvalStore) VerifyAudit(context.Context) (audit.Report, error) {
	s.verifies++
	return s.report, s.resolveErr
}

func approvalRoutes(store *approvalStore, policy approval.Policy) http.Handler {
	api := NewWithInternal(nil, store, testKey, map[int64]bool{8: true}, nil, 0, "").WithFourEyes(policy).WithVerifyInterval(0)
	return api.Routes()
}

func TestVerifyIsCachedAndTimestamped(t *testing.T) {
	store := &approvalStore{report: audit.Report{OK: true, Checked: 2}}
	routes := NewWithInternal(nil, store, testKey, map[int64]bool{8: true}, nil, 0, "").WithVerifyInterval(time.Hour).Routes()
	for range 3 {
		expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/verify", signed(t, "8"), ""), 200)
	}
	if store.verifies != 1 {
		t.Fatalf("%d full verifications for 3 requests", store.verifies)
	}
}

func TestResolveFourEyesThresholdIsPerCurrency(t *testing.T) {
	policy := approval.Policy{Enabled: true, ThresholdMinor: 1000, Currency: "AUD"}
	for _, tc := range []struct {
		name     string
		amount   int64
		currency string
		require  bool
	}{
		{"GBP under the threshold number still needs four-eyes", 10, "GBP", true},
		{"AUD under the threshold needs one operator", 10, "AUD", false},
		{"AUD at the threshold needs two", 1000, "AUD", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store := &approvalStore{resolveCase: cases.Case{ID: 3, Status: "OPEN"}}
			store.item = cases.Case{ID: 3, Status: "OPEN", AmountMinor: &tc.amount, Currency: &tc.currency}
			expect(t, call(approvalRoutes(store, policy), "POST", "/api/v1/operations/disputes/3/resolve", signed(t, "8"), `{"resolution":"ok"}`), 200)
			if store.requireApproval != tc.require {
				t.Fatalf("require=%v", store.requireApproval)
			}
		})
	}
}

func TestResolveAppliesFourEyesPolicy(t *testing.T) {
	amount := func(v int64) *int64 { return &v }
	policy := approval.Policy{Enabled: true, ThresholdMinor: 1000}
	for _, tc := range []struct {
		name          string
		policy        approval.Policy
		authoritative *int64
		body          string
		require       bool
		declared      *int64
	}{
		{"disabled policy", approval.Policy{}, amount(5000), `{"resolution":"ok","amountMinor":999999}`, false, amount(999999)},
		{"below threshold needs one operator", policy, amount(999), `{"resolution":"ok"}`, false, nil},
		{"at threshold needs two", policy, amount(1000), `{"resolution":"ok"}`, true, nil},
		{"above threshold needs two", policy, amount(5000), `{"resolution":"ok"}`, true, nil},
		{"declared low amount cannot bypass a high authoritative amount", policy, amount(5000), `{"resolution":"ok","amountMinor":1}`, true, amount(1)},
		{"declared high amount cannot force approval of a small dispute", policy, amount(10), `{"resolution":"ok","amountMinor":999999}`, false, amount(999999)},
		{"unknown authoritative amount fails closed", policy, nil, `{"resolution":"ok","amountMinor":1}`, true, amount(1)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store := &approvalStore{resolveCase: cases.Case{ID: 3, Status: "OPEN"}}
			store.item = cases.Case{ID: 3, Status: "OPEN", AmountMinor: tc.authoritative}
			routes := approvalRoutes(store, tc.policy)
			request := call(routes, "POST", "/api/v1/operations/disputes/3/resolve", signed(t, "8"), tc.body)
			expect(t, request, 200)
			if store.requireApproval != tc.require || (tc.declared == nil) != (store.amount == nil) || (tc.declared != nil && *tc.declared != *store.amount) {
				t.Fatalf("require=%v declared=%v", store.requireApproval, store.amount)
			}
			if store.actor.ID != 8 || len(store.actor.Roles) != 1 || store.actor.Roles[0] != "operator" {
				t.Fatalf("actor %+v", store.actor)
			}
		})
	}
	store := &approvalStore{}
	routes := approvalRoutes(store, policy)
	expect(t, call(routes, "POST", "/api/v1/operations/disputes/3/resolve", signed(t, "8"), `{"resolution":"ok","amountMinor":-5}`), 400)

	// A dispute that does not exist is a 404 before any resolution is attempted.
	missing := &approvalStore{}
	missing.err = sql.ErrNoRows
	expect(t, call(approvalRoutes(missing, policy), "POST", "/api/v1/operations/disputes/3/resolve", signed(t, "8"), `{"resolution":"ok"}`), 404)
}

func TestPendingResolutionIsAccepted(t *testing.T) {
	store := &approvalStore{resolveCase: cases.Case{ID: 3, Status: "OPEN", Pending: &cases.PendingResolution{Resolution: "ok", ProposedBy: 8, ProposedAt: time.Now()}}}
	routes := approvalRoutes(store, approval.Policy{Enabled: true})
	response := call(routes, "POST", "/api/v1/operations/disputes/3/resolve", signed(t, "8"), `{"resolution":"ok","amountMinor":5}`)
	expect(t, response, 202)
	if !strings.Contains(response.Body.String(), `"pendingResolution"`) {
		t.Fatalf("body %s", response.Body)
	}
}

func TestRequestIDIsAuditedWhenValid(t *testing.T) {
	store := &approvalStore{resolveCase: cases.Case{ID: 3, Status: "RESOLVED"}}
	routes := approvalRoutes(store, approval.Policy{})
	request := func(id string) {
		r, _ := http.NewRequest("POST", "/api/v1/operations/disputes/3/resolve", strings.NewReader(`{"resolution":"ok"}`))
		r.Header.Set("Authorization", signed(t, "8"))
		r.Header.Set("X-Request-Id", id)
		recorder := httptest.NewRecorder()
		routes.ServeHTTP(recorder, r)
		expect(t, recorder, 200)
	}
	request("req-123")
	if store.actor.RequestID != "req-123" {
		t.Fatalf("request id %q", store.actor.RequestID)
	}
	request(strings.Repeat("x", 129))
	if store.actor.RequestID != "" {
		t.Fatalf("oversized request id kept: %q", store.actor.RequestID)
	}
}

func TestApprovalEndpointErrors(t *testing.T) {
	for _, tc := range []struct {
		err  error
		want int
	}{
		{approval.ErrSameOperator, 403},
		{cases.ErrConflict, 409},
		{sql.ErrNoRows, 404},
		{errors.New("boom"), 500},
	} {
		store := &approvalStore{resolveErr: tc.err}
		routes := approvalRoutes(store, approval.Policy{})
		for _, path := range []string{"/api/v1/operations/disputes/3/resolution/approve", "/api/v1/operations/disputes/3/resolution/reject"} {
			expect(t, call(routes, "POST", path, signed(t, "8"), ""), tc.want)
			expect(t, call(routes, "POST", path, signed(t, "9"), ""), 403)
			expect(t, call(routes, "POST", path, "", ""), 401)
			expect(t, call(routes, "POST", strings.Replace(path, "/3/", "/0/", 1), signed(t, "8"), ""), 404)
		}
	}
	ok := approvalRoutes(&approvalStore{resolveCase: cases.Case{ID: 3, Status: "RESOLVED"}}, approval.Policy{})
	expect(t, call(ok, "POST", "/api/v1/operations/disputes/3/resolution/approve", signed(t, "8"), ""), 200)
	expect(t, call(ok, "POST", "/api/v1/operations/disputes/3/resolution/reject", signed(t, "8"), ""), 200)
}

func TestAuditEndpoints(t *testing.T) {
	store := &approvalStore{events: []audit.Event{{Seq: 2, Action: "dispute.resolved"}}, report: audit.Report{OK: true, Checked: 2}}
	routes := approvalRoutes(store, approval.Policy{})
	operator := signed(t, "8")
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=7&limit=25", operator, ""), 200)
	if store.subject != [2]string{"dispute", "7"} || store.limit != 25 {
		t.Fatalf("%v %d", store.subject, store.limit)
	}
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=7&limit=501", operator, ""), 400)
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=7", signed(t, "9"), ""), 403)
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/verify", operator, ""), 200)

	// A broken chain is reported with 409 and the first broken link.
	store.report = audit.Report{OK: false, Checked: 4, FirstBrokenSeq: 5, Reason: "hash does not match the event content (event modified)"}
	broken := call(routes, "GET", "/api/v1/operations/disputes/audit/verify", operator, "")
	expect(t, broken, 409)
	if !strings.Contains(broken.Body.String(), `"firstBrokenSeq":5`) {
		t.Fatalf("body %s", broken.Body)
	}

	store.resolveErr = errors.New("db down")
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/verify", operator, ""), 500)
	expect(t, call(routes, "GET", "/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=7", operator, ""), 500)
}
