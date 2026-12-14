package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	transactionsv1 "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/gen/transactions/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"github.com/golang-jwt/jwt/v5"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

var testKey = []byte("synthetic-test-signing-key-for-disputes")

func token(t *testing.T, method jwt.SigningMethod, identity string, expiry *jwt.NumericDate, key []byte) string {
	t.Helper()
	raw, err := jwt.NewWithClaims(method, claims{UserID: identity, RegisteredClaims: jwt.RegisteredClaims{
		ExpiresAt: expiry,
	}}).SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return "Bearer " + raw
}

func TestResearchDraftRequiresFields(t *testing.T) {
	api := API{internalToken: "token"}
	_, err := api.ResearchDraft(context.Background(), "token", 1, json.RawMessage(`{}`))
	if err == nil || err.Error() != "draft object is required" {
		t.Fatalf("empty draft: %v", err)
	}
}

func signed(t *testing.T, id string) string {
	return token(t, jwt.SigningMethodHS256, id, jwt.NewNumericDate(time.Now().Add(time.Hour)), testKey)
}

func call(handler http.Handler, method, path, auth, body string) *httptest.ResponseRecorder {
	request := httptest.NewRequest(method, path, strings.NewReader(body))
	request.Header.Set("Authorization", auth)
	request.Header.Set("X-User-Id", "8")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}

func expect(t *testing.T, response *httptest.ResponseRecorder, status int) {
	t.Helper()
	if response.Code != status {
		t.Fatalf("status %d, expected %d, body %s", response.Code, status, response.Body)
	}
}

func TestAuthorization(t *testing.T) {
	a := API{secret: testKey}
	routes := a.Routes()
	future := jwt.NewNumericDate(time.Now().Add(time.Hour))
	for _, header := range []string{
		"", "Bearer", "Basic test", "Bearer invalid",
		token(t, jwt.SigningMethodHS384, "8", future, testKey),
		token(t, jwt.SigningMethodHS256, "8", future, []byte("different-signing-key")),
		token(t, jwt.SigningMethodHS256, "8", nil, testKey),
		token(t, jwt.SigningMethodHS256, "8", jwt.NewNumericDate(time.Now().Add(-time.Hour)), testKey),
		token(t, jwt.SigningMethodHS256, "", future, testKey),
		token(t, jwt.SigningMethodHS256, "0", future, testKey),
	} {
		expect(t, call(routes, "GET", "/api/v1/disputes", header, ""), 401)
	}
	expect(t, call(routes, "GET", "/api/v1/operations/disputes", signed(t, "8"), ""), 403)
	expect(t, call(routes, "POST", "/api/v1/operations/disputes/1/resolve", signed(t, "8"), "{}"), 403)
	ids, err := OperatorIDs("8, 12")
	if err != nil || !ids[8] || !ids[12] || ids[1] {
		t.Fatalf("operator allowlist %v, %v", ids, err)
	}
	if ids, err := OperatorIDs(""); err != nil || len(ids) != 0 {
		t.Fatal("empty allowlist should deny everyone")
	}
	if _, err := OperatorIDs("8, x"); err == nil {
		t.Fatal("invalid allowlist accepted")
	}
}

type scriptedLookup struct {
	view TransferView
	err  error
	auth string
}

func (s scriptedLookup) Lookup(_ context.Context, authorization string, _ int64) (TransferView, error) {
	if s.auth != "" && authorization != s.auth {
		return TransferView{}, s.err
	}
	return s.view, s.err
}

type stubTransactions struct {
	view *transactionsv1.TransactionView
	err  error
}

func (s stubTransactions) GetTransaction(context.Context, *transactionsv1.GetTransactionRequest, ...grpc.CallOption) (*transactionsv1.TransactionView, error) {
	return s.view, s.err
}

func TestTransactionLookup(t *testing.T) {
	query := Query{Client: stubTransactions{err: status.Error(codes.Unavailable, "down")}}
	if _, err := query.Lookup(context.Background(), "Bearer token", 4); err == nil {
		t.Fatal("lookup error was ignored")
	}
	query.Client = stubTransactions{view: &transactionsv1.TransactionView{Id: 4, UserId: 7, Type: "TRANSFER", Status: "COMPLETED", AmountMinor: 12345, Currency: "AUD"}}
	view, err := query.Lookup(context.Background(), "Bearer token", 4)
	if err != nil || view.ID != 4 || view.UserID != 7 || view.Type != "TRANSFER" || view.Status != "COMPLETED" ||
		view.AmountMinor != 12345 || view.Currency != "AUD" {
		t.Fatalf("lookup view %+v, %v", view, err)
	}
}

func TestTransferEligibility(t *testing.T) {
	completed := TransferView{ID: 17, UserID: 7, Type: "TRANSFER", Status: "COMPLETED"}
	for _, tc := range []struct {
		view TransferView
		err  error
		want int
	}{
		{completed, nil, 200},
		{TransferView{ID: 17, UserID: 8, Type: "TRANSFER", Status: "COMPLETED"}, nil, 404},
		{TransferView{ID: 18, UserID: 7, Type: "TRANSFER", Status: "COMPLETED"}, nil, 502},
		{TransferView{ID: 17, UserID: 7, Type: "TRANSFER", Status: "PENDING"}, nil, 422},
		{TransferView{ID: 17, UserID: 7, Type: "DEPOSIT", Status: "COMPLETED"}, nil, 422},
		{TransferView{}, status.Error(codes.NotFound, "missing"), 404},
		{TransferView{}, status.Error(codes.PermissionDenied, "denied"), 404},
		{TransferView{}, status.Error(codes.Internal, "down"), 502},
	} {
		a := API{transfers: scriptedLookup{view: tc.view, err: tc.err, auth: "Bearer test"}}
		view, got := a.eligible(context.Background(), "Bearer test", 7, 17)
		if got != tc.want {
			t.Errorf("%+v %v: got %d, want %d", tc.view, tc.err, got, tc.want)
		}
		if got != 200 && view != (TransferView{}) {
			t.Errorf("%+v %v: ineligible transfer returned %+v", tc.view, tc.err, view)
		}
	}
}

// filingStore records what FileDispute passes to Create.
type filingStore struct {
	researchStore
	created    bool
	reasonCode string
}

func (s *filingStore) ByTransfer(context.Context, int64, int64) (cases.Case, error) {
	return cases.Case{}, sql.ErrNoRows
}

func (s *filingStore) Create(_ context.Context, _, transfer int64, reason string, _ time.Duration, _ *cases.Amount, reasonCode string) (cases.Case, bool, error) {
	s.created = true
	s.reasonCode = reasonCode
	return cases.Case{ID: 11, TransferID: transfer, Reason: reason, ReasonCode: reasonCode, Status: "OPEN"}, true, nil
}

func TestFileDisputeReasonCode(t *testing.T) {
	customer := signed(t, "7")
	transfers := scriptedLookup{view: TransferView{ID: 5, UserID: 7, Type: "TRANSFER", Status: "COMPLETED"}}

	store := &filingStore{}
	routes := NewWithInternal(nil, store, testKey, nil, transfers, 0, "").Routes()
	response := call(routes, "POST", "/api/v1/disputes", customer, `{"transferId":5,"reason":"charged twice","reasonCode":"DUPLICATE"}`)
	expect(t, response, 201)
	if !store.created || store.reasonCode != "DUPLICATE" {
		t.Fatalf("store got created=%v reasonCode=%q", store.created, store.reasonCode)
	}
	if got := jsonBody(t, response)["reasonCode"]; got != "DUPLICATE" {
		t.Fatalf("response reasonCode %v in %s", got, response.Body)
	}

	unknown := &filingStore{}
	routes = NewWithInternal(nil, unknown, testKey, nil, transfers, 0, "").Routes()
	response = call(routes, "POST", "/api/v1/disputes", customer, `{"transferId":5,"reason":"charged twice","reasonCode":"FRAUDISH"}`)
	expect(t, response, 400)
	if unknown.created {
		t.Fatal("unknown reasonCode reached the store")
	}
	if message, _ := jsonBody(t, response)["message"].(string); message == "" {
		t.Fatalf("400 body %s is not {message}", response.Body)
	}
}
