package audit

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

var testKey = []byte("synthetic-audit-hmac-key-0123456789")

// build links n events into a valid chain.
func build(t *testing.T, n int) ([]Event, string) {
	t.Helper()
	prev := GenesisHash
	events := make([]Event, 0, n)
	for i := 1; i <= n; i++ {
		e := Event{
			Seq: int64(i), HashAlg: AlgHMACSHA256V1, ActorID: int64(10 + i%2), ActorRoles: []string{"operator"},
			Action: "test.action", SubjectType: "case", SubjectID: "42",
			Before:    json.RawMessage(`{"status":"PENDING","n":150}`),
			After:     json.RawMessage(`{"status":"APPROVED"}`),
			RequestID: "req-1", TraceID: "trace-1",
			OccurredAt: time.Date(2026, 1, 2, 3, 4, 5, 123456000, time.UTC).Add(time.Duration(i) * time.Second),
			PrevHash:   prev,
		}
		h, err := Hash(testKey, e)
		if err != nil {
			t.Fatal(err)
		}
		e.Hash = h
		prev = h
		events = append(events, e)
	}
	return events, prev
}

func TestValidChainVerifies(t *testing.T) {
	events, head := build(t, 5)
	report := VerifyEvents(testKey, events, 5, head)
	if !report.OK || report.Checked != 5 || report.FirstBrokenSeq != 0 || report.VerifiedAt.IsZero() {
		t.Fatalf("%+v", report)
	}
	if empty := VerifyEvents(testKey, nil, 0, GenesisHash); !empty.OK || empty.Checked != 0 {
		t.Fatalf("empty chain: %+v", empty)
	}
}

func TestHashIsKeyedCanonicalAndStable(t *testing.T) {
	events, _ := build(t, 1)
	a := events[0]
	b := a
	// Same JSON, different key order and whitespace, as jsonb would return it.
	b.Before = json.RawMessage(`{ "n": 150, "status": "PENDING" }`)
	b.OccurredAt = a.OccurredAt.In(time.FixedZone("x", 3600))
	ha, _ := Hash(testKey, a)
	hb, _ := Hash(testKey, b)
	if ha != hb {
		t.Fatalf("hash depends on JSON formatting: %s vs %s", ha, hb)
	}
	b.After = json.RawMessage(`{"status":"REJECTED"}`)
	if hc, _ := Hash(testKey, b); hc == ha {
		t.Fatal("hash ignores after state")
	}
	if other, _ := Hash([]byte("a-different-key-of-sufficient-length"), a); other == ha {
		t.Fatal("hash does not depend on the key")
	}
	if len(ha) != 64 {
		t.Fatalf("hash length %d", len(ha))
	}
}

func TestChainCannotBeRecomputedWithoutTheKey(t *testing.T) {
	// Someone with database access but not the key rewrites an event and
	// re-links the rest with a different key: the verifier still rejects it.
	forged := []byte("attacker-without-the-real-key-0123456789")
	prev := GenesisHash
	events := make([]Event, 3)
	for i := range events {
		events[i] = Event{Seq: int64(i + 1), HashAlg: AlgHMACSHA256V1, Action: "x", PrevHash: prev, OccurredAt: time.Unix(1, 0)}
		events[i].Hash, _ = Hash(forged, events[i])
		prev = events[i].Hash
	}
	if report := VerifyEvents(testKey, events, 3, prev); report.OK || report.FirstBrokenSeq != 1 {
		t.Fatalf("forged chain accepted: %+v", report)
	}
}

func TestUnsupportedAlgorithmIsReported(t *testing.T) {
	events, head := build(t, 2)
	events[1].HashAlg = "sha256-v0"
	report := VerifyEvents(testKey, events, 2, head)
	if report.OK || report.FirstBrokenSeq != 2 || !strings.Contains(report.Reason, "unsupported hash algorithm") {
		t.Fatalf("%+v", report)
	}
}

func TestTamperingIsDetected(t *testing.T) {
	cases := map[string]struct {
		mutate func(events []Event) []Event
		broken int64
		reason string
	}{
		"modified content": {func(e []Event) []Event { e[2].After = json.RawMessage(`{"status":"REJECTED"}`); return e }, 3, "modified"},
		"modified actor":   {func(e []Event) []Event { e[1].ActorID = 999; return e }, 2, "modified"},
		"modified time":    {func(e []Event) []Event { e[3].OccurredAt = e[3].OccurredAt.Add(time.Microsecond); return e }, 4, "modified"},
		"rewritten hash": {func(e []Event) []Event {
			e[1].After = json.RawMessage(`{"status":"REJECTED"}`)
			e[1].Hash, _ = Hash(testKey, e[1])
			return e
		}, 3, "prev_hash"},
		"deleted middle": {func(e []Event) []Event { return append(e[:2:2], e[3:]...) }, 4, "sequence gap"},
		"swapped":        {func(e []Event) []Event { e[1], e[2] = e[2], e[1]; return e }, 3, "sequence gap"},
		"relinked prev":  {func(e []Event) []Event { e[3].PrevHash = GenesisHash; return e }, 4, "prev_hash"},
		"deleted first":  {func(e []Event) []Event { return e[1:] }, 2, "sequence gap"},
		"deleted tail":   {func(e []Event) []Event { return e[:4] }, 5, "tail"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			events, head := build(t, 5)
			report := VerifyEvents(testKey, tc.mutate(events), 5, head)
			if report.OK {
				t.Fatal("tampering was not detected")
			}
			if report.FirstBrokenSeq != tc.broken {
				t.Fatalf("first broken seq %d, want %d (%s)", report.FirstBrokenSeq, tc.broken, report.Reason)
			}
			if !strings.Contains(report.Reason, tc.reason) {
				t.Fatalf("reason %q does not mention %q", report.Reason, tc.reason)
			}
		})
	}
}

func TestHeadMismatchDetected(t *testing.T) {
	events, _ := build(t, 3)
	if r := VerifyEvents(testKey, events, 3, strings.Repeat("a", 64)); r.OK || r.FirstBrokenSeq != 4 {
		t.Fatalf("altered head hash: %+v", r)
	}
}

func TestCanonicalRejectsBadJSON(t *testing.T) {
	if _, err := Canonical([]byte(`{"a":`)); err == nil {
		t.Fatal("truncated JSON accepted")
	}
	if _, err := Canonical([]byte(`{} {}`)); err == nil {
		t.Fatal("trailing JSON accepted")
	}
	if out, err := Canonical(nil); err != nil || string(out) != "null" {
		t.Fatalf("%s %v", out, err)
	}
	e := Event{HashAlg: AlgHMACSHA256V1, Before: json.RawMessage(`{bad`)}
	if _, err := Hash(testKey, e); err == nil {
		t.Fatal("hash of invalid state succeeded")
	}
	v := NewVerifier(testKey)
	if v.Add(Event{Seq: 1, HashAlg: AlgHMACSHA256V1, PrevHash: GenesisHash, Before: json.RawMessage(`{bad`)}) {
		t.Fatal("verifier accepted a non-canonical event")
	}
	if v.Add(Event{Seq: 2}) {
		t.Fatal("verifier continued after a break")
	}
}

func TestMarshalStateRejectsFloats(t *testing.T) {
	for _, bad := range []any{
		map[string]any{"amount": 12.5},
		map[string]any{"nested": []any{map[string]any{"x": 0.25}}},
		2.5,
	} {
		if _, err := marshalState(bad); err == nil || !strings.Contains(err.Error(), "floating-point") {
			t.Errorf("%v: %v", bad, err)
		}
	}
	state, err := marshalState(map[string]any{"b": int64(9007199254740993), "a": "1.5", "c": []int{1, 2}, "d": nil})
	if err != nil || string(state) != `{"a":"1.5","b":9007199254740993,"c":[1,2],"d":null}` {
		t.Fatalf("%s %v", state, err)
	}
	if out, err := marshalState(nil); err != nil || string(out) != "null" {
		t.Fatalf("%s %v", out, err)
	}
	if _, err := marshalState(make(chan int)); err == nil {
		t.Fatal("unmarshalable state accepted")
	}
}

func TestNewValidatesSchemaAndKey(t *testing.T) {
	if _, err := New("kyc", []byte("short")); err == nil {
		t.Fatal("short key accepted")
	}
	if _, err := New("kyc", nil); err == nil {
		t.Fatal("missing key accepted")
	}
	if _, err := New("kyc", testKey); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if recover() == nil {
			t.Fatal("unsafe schema name accepted")
		}
	}()
	_, _ = New("kyc; DROP TABLE x", testKey)
}

func TestOperatorAndSystemActors(t *testing.T) {
	a := Operator(7, "r", "t")
	if a.ID != 7 || len(a.Roles) != 1 || a.Roles[0] != "operator" || a.RequestID != "r" || a.TraceID != "t" {
		t.Fatalf("%+v", a)
	}
	if s := System(); s.ID != 0 || s.Roles[0] != "system" {
		t.Fatalf("%+v", s)
	}
}

func TestCacheLimitsFullVerifications(t *testing.T) {
	runs := 0
	run := func(context.Context) (Report, error) {
		runs++
		return Report{OK: true, Checked: int64(runs), VerifiedAt: time.Now()}, nil
	}
	var nilCache *Cache
	for range 2 {
		if _, err := nilCache.Verify(context.Background(), run); err != nil {
			t.Fatal(err)
		}
	}
	if runs != 2 {
		t.Fatalf("a nil cache must not cache: %d runs", runs)
	}
	runs = 0
	cache := NewCache(time.Hour)
	first, _ := cache.Verify(context.Background(), run)
	second, _ := cache.Verify(context.Background(), run)
	if runs != 1 || first.Checked != second.Checked || !first.VerifiedAt.Equal(second.VerifiedAt) {
		t.Fatalf("runs=%d %+v %+v", runs, first, second)
	}
	if _, err := NewCache(0).Verify(context.Background(), run); err != nil || runs != 2 {
		t.Fatalf("zero ttl must always verify: %d", runs)
	}
	failing := NewCache(time.Hour)
	if _, err := failing.Verify(context.Background(), func(context.Context) (Report, error) { return Report{}, context.Canceled }); err == nil {
		t.Fatal("error swallowed")
	}
	if _, err := failing.Verify(context.Background(), run); err != nil || runs != 3 {
		t.Fatal("a failed verification must not be cached")
	}
}
