package client

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

func testSession(t *testing.T, handler http.HandlerFunc, recorder *recording.Writer) *Session {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	c, err := New(config.Config{Targets: map[string]string{"TARGET_BASE_URL": server.URL, "API_GATEWAY_URL": server.URL},
		Timeout: 5 * time.Second, Retries: 2}, telemetry.NewStats(), recorder)
	if err != nil {
		t.Fatal(err)
	}
	return c.Session("test")
}

func reply(w http.ResponseWriter, status int, body string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write([]byte(body))
}

// Repeating a transfer that may have gone through would move the money twice.
func TestOnlyRecognisableWritesAreRepeatedAfterAServerError(t *testing.T) {
	for _, test := range []struct {
		name, operation string
		headers         map[string]any
		want            int32
	}{
		{"a write without a key is sent once", "transactions.deposit", nil, 1},
		{"a write with a key is repeated", "transactions.transfer", M{"Idempotency-Key": UUID()}, 3},
		{"a read is repeated", "accounts.listAccounts", nil, 3},
	} {
		t.Run(test.name, func(t *testing.T) {
			var calls atomic.Int32
			var keys []string
			s := testSession(t, func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				keys = append(keys, r.Header.Get("Idempotency-Key"))
				reply(w, 503, `{}`)
			}, nil)
			_, err := s.Do(t.Context(), test.operation, Call{Headers: test.headers})
			if status := (*StatusError)(nil); !errors.As(err, &status) || status.Status != 503 {
				t.Fatalf("error = %v", err)
			}
			if calls.Load() != test.want {
				t.Errorf("sent %d times, want %d", calls.Load(), test.want)
			}
			for _, key := range keys {
				if key != keys[0] {
					t.Errorf("the key changed between attempts: %v", keys)
				}
			}
		})
	}
}

type M = map[string]any

func TestARateLimitedWriteIsSentAgain(t *testing.T) {
	var calls atomic.Int32
	s := testSession(t, func(w http.ResponseWriter, _ *http.Request) {
		if calls.Add(1) == 1 {
			w.Header().Set("Retry-After", "1")
			reply(w, 429, `{}`)
			return
		}
		reply(w, 201, `{"id":1}`)
	}, nil)
	if _, err := s.Do(t.Context(), "transactions.deposit", Call{Body: M{"amount": 1}}); err != nil {
		t.Fatal(err)
	}
}

// The frontend keeps the token in an HttpOnly cookie and never puts it in the body.
func TestLoginCookieAuthorisesFrontendAndGateway(t *testing.T) {
	s := testSession(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/users/login":
			http.SetCookie(w, &http.Cookie{Name: "auth_token", Value: "abc", Path: "/", HttpOnly: true})
			reply(w, 200, `{"id":1}`)
		case "/api/v1/accounts":
			cookie, err := r.Cookie("auth_token")
			if err != nil || cookie.Value != "abc" || r.Header.Get("Authorization") != "" {
				reply(w, 401, `{}`)
				return
			}
			reply(w, 200, `{}`)
		default:
			if r.Header.Get("Authorization") != "Bearer abc" {
				reply(w, 401, `{}`)
				return
			}
			reply(w, 200, `{"unread":0}`)
		}
	}, nil)
	for _, operation := range []string{"users.login", "accounts.listAccounts", "notifications.unreadNotificationCount"} {
		if _, err := s.Do(t.Context(), operation, Call{}); err != nil {
			t.Error(err)
		}
	}
}

func TestAnExpiredLoginIsRefreshedOnce(t *testing.T) {
	var reads, refreshes atomic.Int32
	s := testSession(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/users/login":
			http.SetCookie(w, &http.Cookie{Name: "refresh_token", Value: "r", Path: "/api/v1/users/refresh"})
			reply(w, 200, `{}`)
		case "/api/v1/users/refresh":
			refreshes.Add(1)
			reply(w, 200, `{}`)
		default:
			if reads.Add(1) == 1 {
				reply(w, 401, `{}`)
				return
			}
			reply(w, 200, `{}`)
		}
	}, nil)
	for _, operation := range []string{"users.login", "accounts.listAccounts"} {
		if _, err := s.Do(t.Context(), operation, Call{}); err != nil {
			t.Fatal(err)
		}
	}
	if refreshes.Load() != 1 || reads.Load() != 2 {
		t.Errorf("%d refreshes and %d reads, want 1 and 2", refreshes.Load(), reads.Load())
	}
}

func TestPollWaitsForTheValueAndToleratesNotFound(t *testing.T) {
	var calls atomic.Int32
	s := testSession(t, func(w http.ResponseWriter, _ *http.Request) {
		switch calls.Add(1) {
		case 1:
			reply(w, 404, `{}`)
		case 2:
			reply(w, 200, `{"status":"PENDING"}`)
		default:
			reply(w, 200, `{"status":"POSTED"}`)
		}
	}, nil)
	call := Call{Path: M{"id": "1"}}
	response, err := s.Poll(t.Context(), "transactions.getMovement", call, 5*time.Second, "status", "POSTED")
	if err != nil || response.Get("status") != "POSTED" {
		t.Fatalf("%v, %v", response, err)
	}
	if _, err := s.Poll(t.Context(), "transactions.getMovement", call, 300*time.Millisecond, "status", "NEVER"); err == nil {
		t.Error("a poll that never succeeds must fail")
	}
}

func TestMissingTargetAndParameterAreReported(t *testing.T) {
	s := testSession(t, func(w http.ResponseWriter, _ *http.Request) { reply(w, 200, `{}`) }, nil)
	_, err := s.Do(t.Context(), "ai.aiHealth", Call{})
	if missing := (*NotConfiguredError)(nil); !errors.As(err, &missing) || missing.Setting != "AI_SERVICE_URL" {
		t.Errorf("error = %v", err)
	}
	if _, err := s.Do(t.Context(), "accounts.getAccount", Call{}); err == nil || !strings.Contains(err.Error(), "path parameter") {
		t.Errorf("error = %v", err)
	}
}

func TestTemplatesResolveToFreshAndReferencedValues(t *testing.T) {
	user, key := Username(), UUID()
	id := (&Response{seq: 7, JSON: M{"items": []any{M{"id": json.Number("41")}}}}).Ref("items.0.id")
	sent, recorded := split(M{"user": user, "again": user, "key": key, "from": id, "note": Sprintf("pay to %s", id),
		"secret": Credential("PASSWORD", "hunter2"), "plain": "as is", "count": 3})
	if got := sent.(M)["from"]; got != json.Number("41") {
		t.Errorf("sent id is %v", got)
	}
	raw, err := json.Marshal(recorded)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), "hunter2") {
		t.Fatalf("the recording has the password: %s", raw)
	}

	r := NewResolver(map[string]string{"PASSWORD": "other"})
	r.Saw(7, M{"items": []any{M{"id": json.Number("99")}}})
	resolved, err := r.Resolve(recorded)
	if err != nil {
		t.Fatal(err)
	}
	got := resolved.(M)
	if got["from"] != json.Number("99") || got["note"] != "pay to 99" || got["secret"] != "other" || got["plain"] != "as is" || got["count"] != 3 {
		t.Errorf("resolved to %v", got)
	}
	if got["user"] == user.String() || got["key"] == key.String() {
		t.Error("the replay reused a name or an idempotency key from the recording")
	}
	if got["user"] != got["again"] {
		t.Error("one user became two")
	}
	if _, err := NewResolver(nil).Resolve(recorded); err == nil {
		t.Error("a missing response or credential must be an error")
	}
}

func TestBillReferencesPassTheirCheckDigit(t *testing.T) {
	for range 200 {
		reference, sum := BillReference().String(), 0
		for i := range reference {
			d := int(reference[len(reference)-1-i] - '0')
			if i%2 == 1 {
				if d *= 2; d > 9 {
					d -= 9
				}
			}
			sum += d
		}
		if len(reference) != 10 || sum%10 != 0 {
			t.Fatalf("%s fails the check", reference)
		}
	}
}

func TestPaceRunsBeforeEveryRequest(t *testing.T) {
	s := testSession(t, func(w http.ResponseWriter, _ *http.Request) { reply(w, 200, `{}`) }, nil)
	paced := 0
	s.client.Pace = func(context.Context) { paced++ }
	for range 2 {
		if _, err := s.Do(t.Context(), "accounts.listAccounts", Call{}); err != nil {
			t.Fatal(err)
		}
	}
	if paced != 2 {
		t.Errorf("paced %d requests, want 2", paced)
	}
}
