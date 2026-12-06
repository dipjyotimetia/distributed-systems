package integration

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

const fakeJobID = "6f1d3c1e-8b0a-4f55-9d57-0c4f8a0b9a11"

// fakeStatementFrontend mirrors the frontend v2 statement routes and the rules in
// ExactAccountsController and StatementJobs: owner-only access, QUEUED jobs that
// refuse a download with 409, and a period document of schema version 2.
type fakeStatementFrontend struct {
	mu      sync.Mutex
	start   time.Time
	asOf    time.Time
	polls   int
	readyAt int // GET status calls before the job is READY; 0 keeps it QUEUED
	failJob bool
}

func newFakeStatementFrontend(readyAt int) *fakeStatementFrontend {
	asOf := time.Now().UTC().Truncate(time.Microsecond)
	return &fakeStatementFrontend{start: asOf.Add(-time.Hour), asOf: asOf, readyAt: readyAt}
}

func (f *fakeStatementFrontend) status() string {
	switch {
	case f.failJob:
		return "FAILED"
	case f.readyAt > 0 && f.polls >= f.readyAt:
		return "READY"
	}
	return "QUEUED"
}

func (f *fakeStatementFrontend) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if r.URL.Path == "/api/v1/users/login" {
		var body struct{ UsernameOrEmail string }
		_ = json.NewDecoder(r.Body).Decode(&body)
		http.SetCookie(w, &http.Cookie{Name: sessionCookieName, Value: "token-" + body.UsernameOrEmail, Path: "/", HttpOnly: true})
		fakeReply(w, http.StatusOK, map[string]string{"username": body.UsernameOrEmail})
		return
	}
	token := r.Header.Get("Authorization")
	if token == "" {
		fakeReply(w, http.StatusUnauthorized, map[string]string{"code": "UNAUTHENTICATED"})
		return
	}
	owner := token == "Bearer token-owner"
	base := "/api/v2/accounts/7/statement-jobs"
	job := map[string]any{"id": fakeJobID, "status": f.status(), "createdAt": f.start, "expiresAt": f.asOf.Add(time.Hour)}
	switch {
	case r.Method == http.MethodGet && r.URL.Path == "/api/v2/accounts/7/balances":
		fakeReply(w, http.StatusOK, map[string]any{"currency": "USD", "postedBalance": "80.00", "heldAmount": "0.00",
			"availableBalance": "80.00", "asOf": f.asOf, "postingCoverageStart": f.start})
	case r.Method == http.MethodGet && r.URL.Path == "/api/v1/transactions":
		fakeReply(w, http.StatusOK, []map[string]any{{"id": 3, "userId": 2, "fromAccountId": nil, "toAccountId": 7,
			"amount": 30, "type": "DEPOSIT", "status": "COMPLETED"}})
	case !owner:
		w.WriteHeader(http.StatusNotFound)
	case r.Method == http.MethodPost && r.URL.Path == base:
		var period struct{ Start, End time.Time }
		if json.NewDecoder(r.Body).Decode(&period) != nil || !period.Start.Equal(f.start) || !period.End.Equal(f.asOf) {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		job["status"] = "QUEUED"
		w.Header().Set("Location", base+"/"+fakeJobID)
		fakeReply(w, http.StatusAccepted, job)
	case r.Method == http.MethodGet && r.URL.Path == base+"/"+fakeJobID:
		f.polls++
		job["status"] = f.status()
		fakeReply(w, http.StatusOK, job)
	case r.Method == http.MethodGet && r.URL.Path == base+"/"+fakeJobID+"/download":
		if f.status() != "READY" {
			w.WriteHeader(http.StatusConflict)
			return
		}
		w.Header().Set("Content-Disposition", `attachment; filename="statement-`+fakeJobID+`.json"`)
		fakeReply(w, http.StatusOK, map[string]any{
			"schemaVersion": 2, "accountId": 7, "period": map[string]any{"start": f.start, "end": f.asOf},
			"currency": "USD", "openingBalance": "0.00", "closingBalance": "80.00", "generatedAt": f.asOf,
			"entries": []map[string]any{
				{"id": 1, "operationId": fakeJobID, "amount": "50.00", "postedAt": f.start.Add(time.Minute), "source": "OPENING"},
				{"id": 2, "operationId": fakeJobID, "amount": "30.00", "postedAt": f.start.Add(2 * time.Minute), "source": "MOVEMENT"},
			},
		})
	default:
		http.NotFound(w, r)
	}
}

func TestStatementJobActivitiesFollowTheV2Contract(t *testing.T) {
	server := httptest.NewServer(newFakeStatementFrontend(2))
	defer server.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	owner, other := Input{User: "owner"}, Input{User: "other"}
	deposit := ledgerEntry{ID: 3, UserID: 2, ToAccountID: 7, Type: "DEPOSIT", Status: "COMPLETED", Amount: 30}
	job, err := a.CreatePeriodStatementJob(ctx, owner, 7)
	if err != nil || job.ID != fakeJobID {
		t.Fatalf("create: %+v, %v", job, err)
	}
	if err := a.AwaitStatementJob(ctx, owner, 7, job.ID, "READY", 10); err != nil {
		t.Fatalf("await: %v", err)
	}
	if _, err := a.VerifyPeriodStatement(ctx, owner, 7, job, 50, deposit); err != nil {
		t.Fatalf("verify: %v", err)
	}
	if err := a.AssertForeignStatementJob(ctx, other, 7, job.ID); err != nil {
		t.Fatalf("foreign: %v", err)
	}
	// A different opening amount or ledger deposit must not be accepted.
	if _, err := a.VerifyPeriodStatement(ctx, owner, 7, job, 51, deposit); err == nil {
		t.Fatal("a wrong opening entry must fail the statement check")
	}
	deposit.Amount = 31
	if _, err := a.VerifyPeriodStatement(ctx, owner, 7, job, 50, deposit); err == nil {
		t.Fatal("a ledger deposit that differs from the entry must fail the statement check")
	}
}

func TestStatementJobQueuedAssertion(t *testing.T) {
	frontend := newFakeStatementFrontend(0)
	server := httptest.NewServer(frontend)
	defer server.Close()
	ctx := context.Background()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	if err := a.AssertStatementJobQueued(ctx, Input{User: "owner"}, 7, fakeJobID); err != nil {
		t.Fatalf("a queued job must pass: %v", err)
	}
	frontend.mu.Lock()
	frontend.readyAt = 1
	frontend.mu.Unlock()
	if err := a.AssertStatementJobQueued(ctx, Input{User: "owner"}, 7, fakeJobID); err == nil {
		t.Fatal("a job that left QUEUED while the worker was stopped must fail")
	}
}

func TestStatementJobFailureEndsPollingAtOnce(t *testing.T) {
	frontend := newFakeStatementFrontend(0)
	frontend.failJob = true
	server := httptest.NewServer(frontend)
	defer server.Close()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	started := time.Now()
	err := a.AwaitStatementJob(context.Background(), Input{User: "owner"}, 7, fakeJobID, "READY", 30)
	if err == nil || !strings.Contains(err.Error(), "FAILED") || time.Since(started) > 5*time.Second {
		t.Fatalf("a FAILED job must end polling immediately, got %v after %s", err, time.Since(started))
	}
}

func TestStatementWorkerControlIsValidated(t *testing.T) {
	a := &Activities{}
	if err := a.ControlStatementWorker(context.Background(), "stop"); err == nil || !strings.Contains(err.Error(), "not configured") {
		t.Fatalf("a missing container must be reported, got %v", err)
	}
	a.StatementWorkerContainer = "container"
	if err := a.ControlStatementWorker(context.Background(), "kill"); err == nil || !strings.Contains(err.Error(), "unsupported") {
		t.Fatalf("an unknown action must be rejected, got %v", err)
	}
}
