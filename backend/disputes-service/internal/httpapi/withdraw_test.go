package httpapi

import (
	"context"
	"database/sql"
	"errors"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
)

type withdrawStore struct {
	researchStore
	customer int64
	id       int64
	item     cases.Case
	err      error
}

func (s *withdrawStore) Withdraw(_ context.Context, customer, id int64) (cases.Case, error) {
	s.customer, s.id = customer, id
	return s.item, s.err
}

func TestWithdrawDispute(t *testing.T) {
	store := &withdrawStore{item: cases.Case{ID: 3, Status: "WITHDRAWN", InvestigationStage: "CLOSED"}}
	routes := New(nil, store, testKey, nil, nil, 0).Routes()
	customer := signed(t, "7")

	response := call(routes, "POST", "/api/v1/disputes/3/withdraw", customer, "")
	expect(t, response, 200)
	if store.customer != 7 || store.id != 3 {
		t.Fatalf("withdraw called for customer %d case %d", store.customer, store.id)
	}
	body := jsonBody(t, response)
	if body["status"] != "WITHDRAWN" || body["investigationStage"] != "CLOSED" {
		t.Fatalf("body %s", response.Body)
	}
	if response.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("missing Cache-Control")
	}

	expect(t, call(routes, "POST", "/api/v1/disputes/3/withdraw", "", ""), 401)

	store.err = sql.ErrNoRows
	missing := call(routes, "POST", "/api/v1/disputes/3/withdraw", customer, "")
	expect(t, missing, 404)
	if jsonBody(t, missing)["message"] != "Dispute not found" {
		t.Fatalf("body %s", missing.Body)
	}

	store.err = cases.ErrConflict
	conflict := call(routes, "POST", "/api/v1/disputes/3/withdraw", customer, "")
	expect(t, conflict, 409)

	store.err = errors.New("db down")
	expect(t, call(routes, "POST", "/api/v1/disputes/3/withdraw", customer, ""), 500)
}
