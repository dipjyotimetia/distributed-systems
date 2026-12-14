package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
	"github.com/golang-jwt/jwt/v5"
)

var secret = []byte("notification-inbox-test-secret-key")

type memory struct {
	events map[string][]*consumer.TransactionEvent
	read   map[string]map[string]time.Time
}

func (m memory) ForUser(_ context.Context, userID string, limit int) ([]*consumer.TransactionEvent, error) {
	events := m.window(userID)
	if len(events) > limit {
		events = events[:limit]
	}
	m.annotate(userID, events)
	return events, nil
}

func (m memory) window(userID string) []*consumer.TransactionEvent {
	events := m.events[userID]
	if len(events) > 1000 {
		return events[:1000]
	}
	return events
}

func (m memory) annotate(userID string, events []*consumer.TransactionEvent) {
	receipts := m.read[userID]
	for _, evt := range events {
		evt.InboxID = evt.NotificationID()
		evt.Read = false
		evt.ReadAt = nil
		if at, ok := receipts[evt.InboxID]; ok && evt.InboxID != "" {
			evt.Read = true
			readAt := at
			evt.ReadAt = &readAt
		}
	}
}

func (m memory) MarkRead(_ context.Context, userID string, ids []string) (int, int, bool, error) {
	events := m.window(userID)
	known := map[string]struct{}{}
	var all []string
	for _, evt := range events {
		id := evt.NotificationID()
		if id == "" {
			continue
		}
		if _, seen := known[id]; seen {
			continue
		}
		known[id] = struct{}{}
		all = append(all, id)
	}
	targets := ids
	if len(ids) == 0 {
		targets = all
	} else {
		for _, id := range ids {
			if _, ok := known[id]; !ok {
				return 0, 0, true, nil
			}
		}
	}
	if m.read[userID] == nil {
		if m.read == nil {
			return 0, 0, false, fmt.Errorf("read receipts are not initialised")
		}
		m.read[userID] = map[string]time.Time{}
	}
	now := time.Now().UTC()
	for _, id := range targets {
		if _, exists := m.read[userID][id]; !exists {
			m.read[userID][id] = now
		}
	}
	unread := 0
	for _, id := range all {
		if _, ok := m.read[userID][id]; !ok {
			unread++
		}
	}
	for _, evt := range events {
		if evt.NotificationID() == "" {
			unread++
		}
	}
	return len(targets), unread, false, nil
}

func (m memory) UnreadCount(_ context.Context, userID string) (int, error) {
	events := m.window(userID)
	receipts := m.read[userID]
	unread := 0
	seen := map[string]struct{}{}
	for _, evt := range events {
		id := evt.NotificationID()
		if id == "" {
			unread++
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		if _, ok := receipts[id]; !ok {
			unread++
		}
	}
	return unread, nil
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

func TestMarkReadIsScopedToTheCustomerAndIdempotent(t *testing.T) {
	inbox := memory{
		events: map[string][]*consumer.TransactionEvent{
			"7": {
				{EventID: "a", UserID: "7", TransactionType: "DEPOSIT", Status: "COMPLETED", Amount: 12},
				{EventID: "b", UserID: "7", TransactionType: "WITHDRAWAL", Status: "COMPLETED", Amount: 4},
			},
			"8": {{EventID: "c", UserID: "8", TransactionType: "DEPOSIT", Status: "COMPLETED", Amount: 99}},
		},
		read: map[string]map[string]time.Time{},
	}
	handler := NewHandler(inbox, secret)
	bearer := token(t, "7")

	if code := postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{"ids":["event:c"]}`).Code; code != http.StatusNotFound {
		t.Fatalf("another customer's id: %d", code)
	}
	if code := postJSON(t, handler, "/api/v1/notifications/me/read", "", `{"ids":["event:a"]}`).Code; code != http.StatusUnauthorized {
		t.Fatalf("missing token: %d", code)
	}
	if code := postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{"ids":["event:nope"]}`).Code; code != http.StatusNotFound {
		t.Fatalf("unknown id: %d", code)
	}
	if unread := get(t, handler, "/api/v1/notifications/me/unread-count", bearer); unread.Code != http.StatusOK || !strings.Contains(unread.Body.String(), `"unread":2`) {
		t.Fatalf("unread before %d %s", unread.Code, unread.Body.String())
	}

	first := postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{"ids":["event:a"]}`)
	if first.Code != http.StatusOK || !strings.Contains(first.Body.String(), `"marked":1`) || !strings.Contains(first.Body.String(), `"unread":1`) {
		t.Fatalf("mark one %d %s", first.Code, first.Body.String())
	}
	again := postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{"ids":["event:a"]}`)
	if again.Code != http.StatusOK || !strings.Contains(again.Body.String(), `"unread":1`) {
		t.Fatalf("repeat %d %s", again.Code, again.Body.String())
	}
	if _, replaced := inbox.read["7"]["event:a"]; !replaced {
		t.Fatal("receipt was not kept")
	}
	firstRead := inbox.read["7"]["event:a"]
	_ = postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{"ids":["event:a"]}`)
	if !inbox.read["7"]["event:a"].Equal(firstRead) {
		t.Fatal("repeat replaced the original read time")
	}

	listed := get(t, handler, "/api/v1/notifications/me", bearer)
	var events []consumer.TransactionEvent
	if err := json.Unmarshal(listed.Body.Bytes(), &events); err != nil || len(events) != 2 {
		t.Fatalf("list %d %s", listed.Code, listed.Body.String())
	}
	byID := map[string]consumer.TransactionEvent{}
	for _, evt := range events {
		byID[evt.InboxID] = evt
	}
	if !byID["event:a"].Read || byID["event:a"].ReadAt == nil || byID["event:b"].Read {
		t.Fatalf("read flags %+v", byID)
	}

	all := postJSON(t, handler, "/api/v1/notifications/me/read", bearer, `{}`)
	if all.Code != http.StatusOK || !strings.Contains(all.Body.String(), `"marked":2`) || !strings.Contains(all.Body.String(), `"unread":0`) {
		t.Fatalf("mark all %d %s", all.Code, all.Body.String())
	}
}

func postJSON(t *testing.T, handler http.Handler, path, bearer, body string) *httptest.ResponseRecorder {
	t.Helper()
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodPost, path, strings.NewReader(body))
	request.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		request.Header.Set("Authorization", "Bearer "+bearer)
	}
	handler.ServeHTTP(recorder, request)
	return recorder
}
