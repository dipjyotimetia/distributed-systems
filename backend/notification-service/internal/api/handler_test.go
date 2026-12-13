package api

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
	"github.com/golang-jwt/jwt/v5"
)

var secret = []byte("notification-inbox-test-secret-key")

type memory struct {
	events map[string][]*consumer.TransactionEvent
}

func (m memory) ForUser(_ context.Context, userID string, limit int) ([]*consumer.TransactionEvent, error) {
	events := m.events[userID]
	if len(events) > limit {
		events = events[:limit]
	}
	return events, nil
}

func TestInboxRequiresTheSignedInCustomer(t *testing.T) {
	handler := NewHandler(memory{events: map[string][]*consumer.TransactionEvent{
		"7": {{UserID: "7", TransactionType: "DEPOSIT", Status: "COMPLETED", Amount: 12,
			Deliveries: map[string]consumer.ChannelDelivery{"email": {State: "DELIVERED", Attempts: 1}}}},
		"8": {{UserID: "8", TransactionType: "WITHDRAWAL", Status: "COMPLETED", Amount: 99}},
	}}, secret)

	missing := httptest.NewRecorder()
	handler.ServeHTTP(missing, httptest.NewRequest(http.MethodGet, "/api/v1/notifications/me", nil))
	if missing.Code != http.StatusUnauthorized {
		t.Fatalf("missing token status %d", missing.Code)
	}

	invalid := httptest.NewRecorder()
	invalidRequest := httptest.NewRequest(http.MethodGet, "/api/v1/notifications/me", nil)
	invalidRequest.Header.Set("Authorization", "Bearer not-a-token")
	handler.ServeHTTP(invalid, invalidRequest)
	if invalid.Code != http.StatusUnauthorized {
		t.Fatalf("invalid token status %d", invalid.Code)
	}

	owned := httptest.NewRecorder()
	ownedRequest := httptest.NewRequest(http.MethodGet, "/api/v1/notifications/me", nil)
	ownedRequest.Header.Set("Authorization", "Bearer "+token(t, "7"))
	handler.ServeHTTP(owned, ownedRequest)
	if owned.Code != http.StatusOK {
		t.Fatalf("owned status %d body %s", owned.Code, owned.Body.String())
	}
	var events []consumer.TransactionEvent
	if err := json.Unmarshal(owned.Body.Bytes(), &events); err != nil {
		t.Fatal(err)
	}
	if len(events) != 1 || events[0].UserID.String() != "7" || events[0].Amount != 12 ||
		events[0].Deliveries["email"].State != "DELIVERED" || events[0].Deliveries["email"].Attempts != 1 {
		t.Fatalf("events %+v", events)
	}
}

func get(t *testing.T, handler http.Handler, path, bearer string) *httptest.ResponseRecorder {
	t.Helper()
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, path, nil)
	if bearer != "" {
		request.Header.Set("Authorization", "Bearer "+bearer)
	}
	handler.ServeHTTP(recorder, request)
	return recorder
}

func TestListingsRequireAuthenticationAndOwnership(t *testing.T) {
	handler := NewHandler(memory{events: map[string][]*consumer.TransactionEvent{
		"7": {{UserID: "7", TransactionType: "DEPOSIT", Status: "COMPLETED", Amount: 12}},
		"8": {{UserID: "8", TransactionType: "WITHDRAWAL", Status: "COMPLETED", Amount: 99}},
	}}, secret)

	for _, path := range []string{"/api/v1/notifications", "/api/v1/notifications/7"} {
		if code := get(t, handler, path, "").Code; code != http.StatusUnauthorized {
			t.Fatalf("%s without a token: %d", path, code)
		}
		if code := get(t, handler, path, "not-a-token").Code; code != http.StatusUnauthorized {
			t.Fatalf("%s with an invalid token: %d", path, code)
		}
	}

	// /api/v1/notifications lists only the caller's own notifications.
	own := get(t, handler, "/api/v1/notifications", token(t, "7"))
	var events []consumer.TransactionEvent
	if err := json.Unmarshal(own.Body.Bytes(), &events); own.Code != http.StatusOK || err != nil || len(events) != 1 || events[0].UserID.String() != "7" {
		t.Fatalf("own listing %d %s", own.Code, own.Body.String())
	}

	if code := get(t, handler, "/api/v1/notifications/7", token(t, "7")).Code; code != http.StatusOK {
		t.Fatalf("own user listing: %d", code)
	}
	if code := get(t, handler, "/api/v1/notifications/8", token(t, "7")).Code; code != http.StatusForbidden {
		t.Fatalf("another user's listing: %d", code)
	}
	for _, roles := range []any{"USER,ADMIN", []string{"ROLE_ADMIN"}} {
		admin := get(t, handler, "/api/v1/notifications/8", tokenWith(t, "1", roles))
		if err := json.Unmarshal(admin.Body.Bytes(), &events); admin.Code != http.StatusOK || err != nil || len(events) != 1 || events[0].UserID.String() != "8" {
			t.Fatalf("admin %v listing %d %s", roles, admin.Code, admin.Body.String())
		}
	}
	if code := get(t, handler, "/api/v1/notifications/8", tokenWith(t, "7", "USER")).Code; code != http.StatusForbidden {
		t.Fatalf("non-admin role listing: %d", code)
	}

	// user-service tokens carry iss/aud; they are accepted, and /me is not mistaken for a user id.
	issued, err := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{
		"userId": "8", "roles": "USER", "iss": "user-service", "aud": "banking-app", "exp": time.Now().Add(time.Hour).Unix(),
	}).SignedString(secret)
	if err != nil {
		t.Fatal(err)
	}
	me := get(t, handler, "/api/v1/notifications/me", issued)
	if err := json.Unmarshal(me.Body.Bytes(), &events); me.Code != http.StatusOK || err != nil || len(events) != 1 || events[0].UserID.String() != "8" {
		t.Fatalf("/me with iss/aud %d %s", me.Code, me.Body.String())
	}
}

func token(t *testing.T, userID string) string {
	return tokenWith(t, userID, nil)
}

func tokenWith(t *testing.T, userID string, roles any) string {
	t.Helper()
	claims := jwt.MapClaims{
		"userId": userID,
		"exp":    time.Now().Add(time.Hour).Unix(),
	}
	if roles != nil {
		claims["roles"] = roles
	}
	signed, err := jwt.NewWithClaims(jwt.SigningMethodHS256, claims).SignedString(secret)
	if err != nil {
		t.Fatal(err)
	}
	return signed
}
