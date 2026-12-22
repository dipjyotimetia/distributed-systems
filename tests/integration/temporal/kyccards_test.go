package integration

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

// fakeKYCFrontend mirrors the frontend KYC and cards routes (frontend/src/app/api/v1)
// and the service rules behind them (backend/kyc-service, backend/cards-service),
// including the gRPC-to-HTTP mapping in frontend/src/lib/grpc/http.ts.
type fakeKYCFrontend struct {
	mu        sync.Mutex
	users     map[string]int64
	operators map[int64]bool
	owners    map[int64]int64
	latest    map[int64]*kycCase
	cases     map[string]*kycCase
	cards     map[int64][]cardRecord
	auths     map[string]cardAuthorization
	// proposed holds the operator who made the first approval of a high-risk case.
	proposed      map[string]int64
	workerStopped bool
}

func newFakeKYCFrontend() *fakeKYCFrontend {
	return &fakeKYCFrontend{
		users:     map[string]int64{"op": 1, "customer": 2, "rejected": 3, "op2": 4, "queued": 5},
		operators: map[int64]bool{1: true, 4: true},
		owners:    map[int64]int64{7: 2, 8: 3},
		latest:    map[int64]*kycCase{},
		cases:     map[string]*kycCase{},
		cards:     map[int64][]cardRecord{},
		auths:     map[string]cardAuthorization{},
		proposed:  map[string]int64{},
	}
}

func fakeReply(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func fakeError(w http.ResponseWriter, status int, message string) {
	fakeReply(w, status, map[string]string{"message": message})
}

func (f *fakeKYCFrontend) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if r.URL.Path == "/api/v1/users/login" {
		var body struct{ UsernameOrEmail string }
		_ = json.NewDecoder(r.Body).Decode(&body)
		http.SetCookie(w, &http.Cookie{Name: sessionCookieName, Value: "token-" + body.UsernameOrEmail, Path: "/", HttpOnly: true})
		fakeReply(w, http.StatusOK, map[string]string{"username": body.UsernameOrEmail})
		return
	}
	user := f.users[strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer token-")]
	if user == 0 {
		fakeError(w, http.StatusUnauthorized, messageSignIn)
		return
	}
	var body map[string]any
	_ = json.NewDecoder(r.Body).Decode(&body)
	switch r.Method + " " + r.URL.Path {
	case "GET /api/v1/kyc":
		status := kycStatus{Status: "NONE"}
		if item := f.latest[user]; item != nil {
			if item.DocumentReference == kycDocument && !f.workerStopped {
				item.Status = "APPROVED"
			}
			status = kycStatus{Status: item.Status, Latest: item}
		}
		fakeReply(w, http.StatusOK, status)
	case "POST /api/v1/kyc":
		if item := f.latest[user]; item != nil && (item.Status == "PENDING" || item.Status == "APPROVED") {
			fakeReply(w, http.StatusOK, item)
			return
		}
		item := &kycCase{ID: fmt.Sprintf("case-%d", len(f.cases)+1), CustomerID: strconv.FormatInt(user, 10),
			FullName: body["fullName"].(string), DocumentReference: body["documentReference"].(string), Status: "PENDING"}
		f.latest[user], f.cases[item.ID] = item, item
		if item.DocumentReference == "REJECT" {
			// The review workflow completes this one without a human.
			defer func() { item.Status = "REJECTED" }()
		}
		fakeReply(w, http.StatusOK, item)
	case "GET /api/v1/operations/kyc", "POST /api/v1/operations/kyc":
		if !f.operators[user] {
			fakeError(w, http.StatusForbidden, messageNotOperator)
			return
		}
		if r.Method == http.MethodGet {
			queue := kycQueue{Cases: []kycCase{}}
			for _, item := range f.cases {
				if item.Status == "PENDING" && item.DocumentReference != kycDocument {
					queue.Cases = append(queue.Cases, *item)
				}
			}
			fakeReply(w, http.StatusOK, queue)
			return
		}
		item := f.cases[fmt.Sprint(body["caseId"])]
		if item == nil || item.Status != "PENDING" {
			fakeError(w, http.StatusConflict, messageNotPending)
			return
		}
		if item.DocumentReference == kycFourEyesReference && body["approve"] == true {
			switch f.proposed[item.ID] {
			case 0:
				f.proposed[item.ID] = user
				// Only operators see the proposal; the customer's own view stays PENDING.
				view := *item
				view.Status = "PENDING_APPROVAL"
				fakeReply(w, http.StatusOK, view)
				return
			case user:
				fakeError(w, http.StatusForbidden, messageSameOperator)
				return
			}
		}
		item.Status = map[bool]string{true: "APPROVED", false: "REJECTED"}[body["approve"] == true]
		fakeReply(w, http.StatusOK, item)
	case "GET /api/v1/cards":
		cards := f.cards[user]
		if cards == nil {
			cards = []cardRecord{}
		}
		fakeReply(w, http.StatusOK, cardList{Cards: cards})
	case "POST /api/v1/cards":
		if item := f.latest[user]; item == nil || item.Status != "APPROVED" {
			fakeError(w, http.StatusForbidden, messageNeedsKYC)
			return
		}
		account := int64(body["accountId"].(float64))
		if f.owners[account] != user {
			fakeError(w, http.StatusForbidden, messageNotOwned)
			return
		}
		card := cardRecord{Token: fmt.Sprintf("card-%d", account), AccountID: strconv.FormatInt(account, 10), LastFour: "0042"}
		f.cards[user] = append(f.cards[user], card)
		fakeReply(w, http.StatusOK, card)
	case "POST /api/v1/cards/authorize":
		key, amount, merchant := fmt.Sprint(body["idempotencyKey"]), fmt.Sprint(body["amount"]), fmt.Sprint(body["merchant"])
		if key == "" || amount == "" || merchant == "" {
			fakeError(w, http.StatusBadRequest, messageInvalidInput)
			return
		}
		if prior, ok := f.auths[key]; ok {
			if prior.Amount != amount || prior.Merchant != merchant {
				fakeError(w, http.StatusConflict, messageKeyReused)
				return
			}
			fakeReply(w, http.StatusOK, prior)
			return
		}
		// Mirrors fraud-service's amount rule: a purchase above USD 1000 is declined.
		value, err := strconv.ParseFloat(amount, 64)
		if err != nil || value <= 0 {
			fakeError(w, http.StatusBadRequest, messageInvalidInput)
			return
		}
		item := cardAuthorization{ID: fmt.Sprintf("auth-%d", len(f.auths)+1), CardToken: fmt.Sprint(body["cardToken"]),
			Approved: value <= 1000, Reason: cardsApprovalReason, Amount: amount, Merchant: merchant}
		if !item.Approved {
			item.Reason = cardsLimitDecline
		}
		f.auths[key] = item
		fakeReply(w, http.StatusOK, item)
	default:
		http.NotFound(w, r)
	}
}

func TestKYCCardsActivitiesFollowTheFrontendContract(t *testing.T) {
	frontend := newFakeKYCFrontend()
	server := httptest.NewServer(frontend)
	defer server.Close()
	previous := kycPendingHold
	kycPendingHold = 1
	defer func() { kycPendingHold = previous }()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	operator, customer, rejected := Input{User: "op"}, Input{User: "customer"}, Input{User: "rejected"}
	must := func(step string, err error) {
		t.Helper()
		if err != nil {
			t.Fatalf("%s: %v", step, err)
		}
	}
	must("services", a.AwaitKYCServices(ctx, customer, 5))
	must("operator", a.AssertKYCOperator(ctx, operator, customer))
	must("card before KYC", a.AssertCardRequiresKYC(ctx, customer, 7, "NONE"))
	review, err := a.ApplyKYC(ctx, customer, 2, "REVIEW")
	must("apply", err)
	must("pending", a.AssertKYCPending(ctx, customer, operator, review, 7))
	approved, err := a.DecideKYC(ctx, operator, review, true)
	must("decide", err)
	must("approved", a.AwaitKYCStatus(ctx, customer, "APPROVED", 5))
	card, err := a.IssueCard(ctx, customer, 7)
	must("issue", err)
	must("foreign account", a.AssertCardOnForeignAccount(ctx, customer, 8))
	must("list", a.VerifyCardList(ctx, customer, rejected, card))
	charge, err := a.AuthorizeCard(ctx, customer, card, cardsChargeKey, cardsAuthorization, "COFFEE", true, cardsApprovalReason)
	must("authorize", err)
	must("replay", a.AssertAuthorizationReplay(ctx, customer, card, cardsChargeKey, charge))
	_, err = a.AuthorizeCard(ctx, customer, card, "decline", cardsOverLimit, "COFFEE", false, cardsLimitDecline)
	must("decline", err)
	refused, err := a.ApplyKYC(ctx, rejected, 3, "REJECT")
	must("apply reject", err)
	must("rejected", a.AwaitKYCStatus(ctx, rejected, "REJECTED", 5))
	must("card after rejection", a.AssertCardRequiresKYC(ctx, rejected, 8, "REJECTED"))
	must("decide conflict", a.AssertDecideConflict(ctx, operator, []kycCase{approved, refused}))

	control := func(stopped bool) {
		frontend.mu.Lock()
		defer frontend.mu.Unlock()
		frontend.workerStopped = stopped
	}
	queued, second := Input{User: "queued"}, Input{User: "op2"}
	control(true)
	waiting, err := a.ApplyKYC(ctx, queued, 5, kycDocument)
	must("apply during the outage", err)
	must("waiting", a.AssertKYCWaiting(ctx, queued, operator, waiting))
	control(false)
	must("approved after the outage", a.AwaitKYCStatus(ctx, queued, "APPROVED", 5))
	if err := a.AssertKYCWaiting(ctx, queued, operator, waiting); err == nil {
		t.Fatal("a case decided while the worker should be stopped must be reported")
	}

	highRisk, err := a.ApplyKYC(ctx, rejected, 3, kycFourEyesReference)
	must("apply high risk", err)
	must("first operator", a.AssertKYCNeedsSecondOperator(ctx, rejected, operator, highRisk))
	_, err = a.DecideKYC(ctx, second, highRisk, true)
	must("second operator", err)
	must("approved by two operators", a.AwaitKYCStatus(ctx, rejected, "APPROVED", 5))
}

func TestKYCHighRiskApprovalByOneOperatorIsReported(t *testing.T) {
	server := httptest.NewServer(newFakeKYCFrontend())
	defer server.Close()
	ctx := context.Background()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	item, err := a.ApplyKYC(ctx, Input{User: "customer"}, 2, "REVIEW")
	if err != nil {
		t.Fatal(err)
	}
	// REVIEW is not a high-risk reference, so the first operator's approval is final.
	err = a.AssertKYCNeedsSecondOperator(ctx, Input{User: "customer"}, Input{User: "op"}, item)
	if err == nil || !strings.Contains(err.Error(), "KYC_FOUR_EYES_REFERENCES") {
		t.Fatalf("a single-operator approval must be reported, got %v", err)
	}
}

func TestKYCCardsActivitiesRejectWrongBehaviour(t *testing.T) {
	server := httptest.NewServer(newFakeKYCFrontend())
	defer server.Close()
	ctx := context.Background()
	a := &Activities{Frontend: server.URL, Password: "synthetic"}
	// A customer that is not an operator.
	if err := a.AssertKYCOperator(ctx, Input{User: "customer"}, Input{User: "rejected"}); err == nil ||
		!strings.Contains(err.Error(), "KYC_OPERATOR_IDS") {
		t.Fatalf("expected the operator misconfiguration to be named, got %v", err)
	}
	// IssueCard succeeds only after approval, so the pre-KYC assertion must fail once approved.
	review, err := a.ApplyKYC(ctx, Input{User: "customer"}, 2, "REVIEW")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := a.DecideKYC(ctx, Input{User: "op"}, review, true); err != nil {
		t.Fatal(err)
	}
	if err := a.AssertCardRequiresKYC(ctx, Input{User: "customer"}, 7, "APPROVED"); err == nil {
		t.Fatal("an approved customer must not be refused a card")
	}
	if _, err := a.ApplyKYC(ctx, Input{User: "rejected"}, 9, "REVIEW"); err == nil {
		t.Fatal("an application for another customer ID must be rejected")
	}
}

func TestPollUntil(t *testing.T) {
	ctx := context.Background()
	attempts := 0
	err := pollUntil(ctx, time.Second, time.Millisecond, func(context.Context) (bool, error) {
		attempts++
		if attempts < 3 {
			return false, errors.New("starting")
		}
		return true, nil
	})
	if err != nil || attempts != 3 {
		t.Fatalf("expected success on the third attempt, got %d attempts and %v", attempts, err)
	}
	attempts = 0
	err = pollUntil(ctx, time.Second, time.Millisecond, func(context.Context) (bool, error) {
		attempts++
		return false, permanent(errors.New("failed for good"))
	})
	if err == nil || err.Error() != "failed for good" || attempts != 1 {
		t.Fatalf("a permanent error must end polling at once, got %d attempts and %v", attempts, err)
	}
	err = pollUntil(ctx, 20*time.Millisecond, time.Millisecond, func(context.Context) (bool, error) {
		return false, errors.New("still queued")
	})
	if err == nil || !strings.Contains(err.Error(), "still queued") {
		t.Fatalf("the timeout must report the last transient error, got %v", err)
	}
}
