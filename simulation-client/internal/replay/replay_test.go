package replay

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

// bank hands out ids from its own counter, so a replay that reuses recorded ids fails.
type bank struct {
	mu        sync.Mutex
	next      int
	accounts  map[string]bool
	transfers map[string]string
	broken    bool
}

func (b *bank) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	b.mu.Lock()
	defer b.mu.Unlock()
	var body map[string]any
	_ = json.NewDecoder(r.Body).Decode(&body) // GETs have no body
	w.Header().Set("Content-Type", "application/json")
	switch {
	case r.Method == http.MethodPost && r.URL.Path == "/api/v1/accounts":
		b.next++
		id := fmt.Sprint(b.next)
		b.accounts[id] = true
		w.WriteHeader(http.StatusCreated)
		fmt.Fprintf(w, `{"id":%s,"status":"ACTIVE"}`, id)
	case r.URL.Path == "/api/v1/transactions/transfer":
		if !b.accounts[fmt.Sprint(body["fromAccountId"])] || !b.accounts[fmt.Sprint(body["toAccountId"])] {
			w.WriteHeader(http.StatusNotFound)
			fmt.Fprint(w, `{}`)
			return
		}
		key := r.Header.Get("Idempotency-Key")
		if b.transfers[key] == "" {
			b.next++
			b.transfers[key] = fmt.Sprint(b.next)
		}
		if b.broken {
			fmt.Fprintf(w, `{"id":"%s"}`, b.transfers[key])
			return
		}
		fmt.Fprintf(w, `{"id":%s,"status":"COMPLETED"}`, b.transfers[key])
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func newBank(t *testing.T, first int, recorder *recording.Writer) (*bank, *client.Client) {
	t.Helper()
	b := &bank{next: first, accounts: map[string]bool{}, transfers: map[string]string{}}
	server := httptest.NewServer(b)
	t.Cleanup(server.Close)
	c, err := client.New(config.Config{Targets: map[string]string{"TARGET_BASE_URL": server.URL}, Timeout: 5 * time.Second}, telemetry.NewStats(), recorder)
	if err != nil {
		t.Fatal(err)
	}
	return b, c
}

// record runs two customers at once: each opens two accounts and sends one transfer twice.
func record(t *testing.T) []recording.HTTP {
	t.Helper()
	var file bytes.Buffer
	recorder := recording.NewWriter(&file)
	_, c := newBank(t, 0, recorder)
	var running sync.WaitGroup
	for range 2 {
		running.Go(func() {
			ctx, s := c.Group(t.Context()), c.Session("customer")
			var ids []any
			for range 2 {
				opened, err := s.Do(ctx, "accounts.createAccount", client.Call{Body: map[string]any{"accountType": "SAVINGS"}})
				if err != nil {
					t.Error(err)
					return
				}
				ids = append(ids, opened.Ref("id"))
			}
			transfer := client.Call{Headers: map[string]any{"Idempotency-Key": client.UUID()}, Body: map[string]any{"fromAccountId": ids[0], "toAccountId": ids[1], "amount": 5}}
			for range 2 {
				if _, err := s.Do(ctx, "transactions.transfer", transfer); err != nil {
					t.Error(err)
				}
			}
		})
	}
	running.Wait()
	if _, _, err := recorder.Flush(); err != nil {
		t.Fatal(err)
	}
	entries, err := recording.Read(&file)
	if err != nil {
		t.Fatal(err)
	}
	var out []recording.HTTP
	for _, e := range entries {
		out = append(out, *e.HTTP)
	}
	return out
}

func TestReplayUsesTheNewBanksIDsAndKeepsRetriesTogether(t *testing.T) {
	entries := record(t)
	target, c := newBank(t, 5000, nil)
	report, err := HTTP(t.Context(), c, entries, nil, 0)
	if err != nil || report.Requests != 8 || len(report.Differences) != 0 {
		t.Fatalf("%+v, %v", report, err)
	}
	if len(target.transfers) != 2 {
		t.Errorf("the replay made %d transfers, want 2 that were each sent twice", len(target.transfers))
	}
	// Replaying again must be new traffic, not retries of the first replay.
	if _, err := HTTP(t.Context(), c, entries, nil, 0); err != nil {
		t.Fatal(err)
	}
	if len(target.transfers) != 4 {
		t.Errorf("after a second replay there are %d transfers, want 4", len(target.transfers))
	}
}

func TestReplayReportsAChangedReply(t *testing.T) {
	entries := record(t)
	target, c := newBank(t, 100, nil)
	target.broken = true
	report, err := HTTP(t.Context(), c, entries, nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	var problems []string
	for _, d := range report.Differences {
		problems = append(problems, d.Problem)
	}
	text := strings.Join(problems, "; ")
	if !strings.Contains(text, "status is missing") || !strings.Contains(text, "id is text, recorded a number") {
		t.Errorf("differences are %q", text)
	}
}

func TestCompare(t *testing.T) {
	entry := recording.HTTP{Status: 200, Response: map[string]any{"a": "x", "gone": nil, "list": []any{map[string]any{"n": json.Number("1")}}, "empty": []any{}}}
	for name, test := range map[string]struct {
		status int
		body   any
		want   int
	}{
		"same shape, new values and fields": {200, map[string]any{"a": "y", "list": []any{map[string]any{"n": json.Number("2"), "new": true}}, "empty": []any{"z"}}, 0},
		"null says nothing":                 {200, map[string]any{"a": nil, "list": []any{}, "empty": nil}, 0},
		"other status":                      {500, nil, 1},
		"missing and changed fields":        {200, map[string]any{"list": []any{map[string]any{"n": "2"}}, "empty": "text"}, 3},
	} {
		if got := compare(entry, &client.Response{Status: test.status, JSON: test.body}, nil); len(got) != test.want {
			t.Errorf("%s: %q, want %d problems", name, got, test.want)
		}
	}
}

func TestDependencies(t *testing.T) {
	entries := []recording.HTTP{
		{Seq: 1, Group: 1, Session: "a", StartMs: 0, OffsetMs: 10},
		{Seq: 2, Group: 2, Session: "b", StartMs: 0, OffsetMs: 11},
		{Seq: 3, Group: 1, Session: "staff", StartMs: 12, OffsetMs: 20, Path: map[string]string{"id": "${ref:2:id}"}},
		{Seq: 4, Group: 2, Session: "staff", StartMs: 15, OffsetMs: 22}, // overlapped request 3
		{Seq: 5, Group: 3, Session: "staff", StartMs: 30, OffsetMs: 40},
	}
	if got, want := fmt.Sprint(dependencies(entries)), "[[] [] [1 2] [2] [4]]"; got != want {
		t.Errorf("dependencies are %s, want %s", got, want)
	}
}
