package integration

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

// The Java reference value of UUID.nameUUIDFromBytes("test".getBytes()).
func TestNameUUIDMatchesJava(t *testing.T) {
	if got := nameUUID([]byte("test")); got != "098f6bcd-4621-3373-8ade-4e832627b4f6" {
		t.Fatalf("name UUID %q does not match the Java value", got)
	}
	if got, want := movementEventID("m", "POSTED"), nameUUID([]byte("m:POSTED")); got != want {
		t.Fatalf("event ID %q, want %q", got, want)
	}
}

func lifecycleFixture() []movementRecord {
	return []movementRecord{
		{ID: "11111111-1111-4111-8111-111111111111", Type: "DEPOSIT", Amount: "12.50", Status: "POSTED", To: 7},
		{ID: "22222222-2222-4222-8222-222222222222", Type: "TRANSFER", Amount: "3.75", Status: "REJECTED", From: 7, To: 8},
	}
}

func lifecycleOutput(records []movementRecord, mutate func(index int, event map[string]any)) []byte {
	var out strings.Builder
	index := 0
	for _, record := range records {
		for _, status := range []string{"PENDING", record.Status} {
			event := map[string]any{
				"schemaVersion": 1, "eventId": movementEventID(record.ID, status), "movementId": record.ID,
				"type": record.Type, "status": status, "occurredAt": "2026-01-02T03:04:05.123456Z",
				"money":         map[string]any{"currency": "USD", "amount": record.Amount},
				"fromAccountId": nil, "toAccountId": nil,
			}
			if record.From != 0 {
				event["fromAccountId"] = record.From
			}
			if record.To != 0 {
				event["toAccountId"] = map[string]any{"long": record.To}
			}
			if mutate != nil {
				mutate(index, event)
			}
			raw, _ := json.Marshal(event)
			fmt.Fprintf(&out, `{"partition":0,"offset":%d,"key":%q,"start":0,"end":4,"event":%s}`, index, record.ID, raw)
			index++
		}
	}
	return []byte(out.String())
}

func TestCheckLifecycleEvents(t *testing.T) {
	records := lifecycleFixture()
	if _, err := checkLifecycleEvents(lifecycleOutput(records, nil), records); err != nil {
		t.Fatal(err)
	}
	for name, mutate := range map[string]func(int, map[string]any){
		"duplicate event ID": func(index int, event map[string]any) {
			if index == 3 {
				event["eventId"] = movementEventID(records[0].ID, "PENDING")
			}
		},
		"wrong amount": func(index int, event map[string]any) {
			if index == 1 {
				event["money"] = map[string]any{"currency": "USD", "amount": "12.5"}
			}
		},
		"wrong account": func(index int, event map[string]any) {
			if index == 2 {
				event["fromAccountId"] = 99
			}
		},
		"non UTC timestamp": func(index int, event map[string]any) {
			if index == 0 {
				event["occurredAt"] = "2026-01-02T03:04:05+01:00"
			}
		},
		"wrong status": func(index int, event map[string]any) {
			if index == 3 {
				event["status"] = "POSTED"
			}
		},
	} {
		if _, err := checkLifecycleEvents(lifecycleOutput(records, mutate), records); err == nil {
			t.Errorf("%s was accepted", name)
		}
	}
	output := lifecycleOutput(records, nil)
	if _, err := checkLifecycleEvents(output[:len(output)/2], records); err == nil {
		t.Error("a truncated topic read was accepted")
	}
	extra := strings.ReplaceAll(string(output), `"end":4`, `"end":5`)
	if _, err := checkLifecycleEvents([]byte(extra), records); err == nil {
		t.Error("an unexpected extra topic record was accepted")
	}
	swapped := strings.NewReplacer(`"offset":0`, `"offset":9`).Replace(string(output))
	if _, err := checkLifecycleEvents([]byte(swapped), records); err == nil {
		t.Error("a terminal event published before PENDING was accepted")
	}
}

// fakeEdge models the gateway rules these checks depend on (AuthenticationFilter, RouterValidator,
// the Redis rate limiter) plus the frontend and accounts routes behind them.
type fakeEdge struct {
	mu          sync.Mutex
	trustHeader bool // vulnerable mode: believe a client-supplied X-User-Id
	unlimited   bool // vulnerable mode: no rate limiter
	buckets     map[int64]*bucket
}

type bucket struct {
	tokens float64
	last   time.Time
}

var fakeUsers = map[string]int64{"alice": 1, "aliceb": 2}

const fakeForeignAccount = 100 // owned by aliceb

func (f *fakeEdge) user(token string) (int64, bool) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 || parts[2] == "" {
		return 0, false
	}
	header, err := decodeSegment(parts[0])
	if err != nil || header["alg"] != "HS256" {
		return 0, false
	}
	mac := hmac.New(sha256.New, []byte(defaultJWTSecret))
	mac.Write([]byte(parts[0] + "." + parts[1]))
	if b64(mac.Sum(nil)) != parts[2] {
		return 0, false
	}
	claims, err := decodeSegment(parts[1])
	if err != nil {
		return 0, false
	}
	exp, err := claims["exp"].(json.Number).Int64()
	if err != nil || exp <= time.Now().Unix() {
		return 0, false
	}
	id, err := userIDClaim(claims)
	return id, err == nil
}

func (f *fakeEdge) allow(user int64) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	now := time.Now()
	b := f.buckets[user]
	if b == nil {
		b = &bucket{tokens: 20, last: now}
		f.buckets[user] = b
	}
	b.tokens = min(20, b.tokens+now.Sub(b.last).Seconds()*10)
	b.last = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

func (f *fakeEdge) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := r.URL.Path
	w.Header().Set("Content-Type", "application/json")
	switch {
	case path == "/api/v1/users/login":
		var body struct{ UsernameOrEmail string }
		_ = json.NewDecoder(r.Body).Decode(&body)
		id := fakeUsers[body.UsernameOrEmail]
		header := map[string]any{"alg": "HS256", "typ": "JWT"}
		claims := map[string]any{"sub": body.UsernameOrEmail, "userId": strconv.FormatInt(id, 10), "roles": "USER", "exp": time.Now().Unix() + 3600}
		http.SetCookie(w, &http.Cookie{Name: sessionCookieName, Value: signJWT(defaultJWTSecret, header, claims), Path: "/", HttpOnly: true})
		_ = json.NewEncoder(w).Encode(map[string]any{"id": id})
		return
	case path == "/api/v1/users/check-username":
		_ = json.NewEncoder(w).Encode(map[string]any{"success": true, "available": true})
		return
	}
	authorization := r.Header.Get("Authorization")
	token, bearerScheme := strings.CutPrefix(authorization, "Bearer ")
	user, valid := f.user(token)
	if !bearerScheme || !valid {
		if strings.HasPrefix(path, "/api/v1/movements") {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"code":"UNAUTHENTICATED"}`))
			return
		}
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	if f.trustHeader {
		if spoofed, err := strconv.ParseInt(r.Header.Get("X-User-Id"), 10, 64); err == nil {
			user = spoofed
		}
	}
	if !f.unlimited && !f.allow(user) {
		w.Header().Set("X-RateLimit-Burst-Capacity", "20")
		w.Header().Set("X-RateLimit-Replenish-Rate", "10")
		w.WriteHeader(http.StatusTooManyRequests)
		return
	}
	switch path {
	case "/api/v1/accounts":
		_, _ = w.Write([]byte("[]"))
	case fmt.Sprintf("/api/v1/accounts/%d", fakeForeignAccount):
		if user != fakeUsers["aliceb"] {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		_, _ = fmt.Fprintf(w, `{"id":%d,"userId":%d}`, fakeForeignAccount, user)
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func fakeEdgeActivities(t *testing.T, edge *fakeEdge) *Activities {
	t.Helper()
	edge.buckets = make(map[int64]*bucket)
	server := httptest.NewServer(edge)
	t.Cleanup(server.Close)
	t.Setenv("MICROSVC_GATEWAY", server.URL)
	return &Activities{Frontend: server.URL, Password: "synthetic"}
}

func TestGatewayEdgeChecksAgainstModel(t *testing.T) {
	a := fakeEdgeActivities(t, &fakeEdge{})
	ctx := t.Context()
	input := Input{User: "alice"}
	if _, err := a.AssertGatewayAuthentication(ctx, input); err != nil {
		t.Fatal(err)
	}
	if _, err := a.AssertGatewayIdentityBoundary(ctx, input, fakeForeignAccount); err != nil {
		t.Fatal(err)
	}
	evidence, err := a.AssertGatewayRateLimit(ctx, input)
	if err != nil {
		t.Fatal(err)
	}
	t.Log(evidence.Observed)
}

func TestGatewayEdgeChecksCatchRegressions(t *testing.T) {
	input := Input{User: "alice"}
	t.Run("header trusted over the token", func(t *testing.T) {
		a := fakeEdgeActivities(t, &fakeEdge{trustHeader: true})
		_, err := a.AssertGatewayIdentityBoundary(t.Context(), input, fakeForeignAccount)
		if err == nil || !strings.Contains(err.Error(), "expected an empty 404") {
			t.Fatalf("spoofed X-User-Id exposure was not reported: %v", err)
		}
	})
	t.Run("missing rate limiter", func(t *testing.T) {
		a := fakeEdgeActivities(t, &fakeEdge{unlimited: true})
		_, err := a.AssertGatewayRateLimit(t.Context(), input)
		if err == nil || !strings.Contains(err.Error(), "never throttled") {
			t.Fatalf("a burst that was never throttled was not reported: %v", err)
		}
	})
	t.Run("wrong signing key", func(t *testing.T) {
		a := fakeEdgeActivities(t, &fakeEdge{})
		t.Setenv("MICROSVC_JWT_SECRET", "another-key-than-the-gateway-one-0123456789")
		_, err := a.AssertGatewayAuthentication(t.Context(), input)
		if err == nil || !strings.Contains(err.Error(), "MICROSVC_JWT_SECRET") {
			t.Fatalf("a harness key the gateway rejects was not reported: %v", err)
		}
	})
}
