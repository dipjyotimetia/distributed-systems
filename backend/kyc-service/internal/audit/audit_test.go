package audit

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// build links n events into a valid chain.
func build(t *testing.T, n int) ([]Event, string) {
	t.Helper()
	prev := GenesisHash
	events := make([]Event, 0, n)
	for i := 1; i <= n; i++ {
		e := Event{
			Seq: int64(i), ActorID: int64(10 + i%2), ActorRoles: []string{"operator"},
			Action: "test.action", SubjectType: "case", SubjectID: "42",
			Before:    json.RawMessage(`{"status":"PENDING","n":1.50}`),
			After:     json.RawMessage(`{"status":"APPROVED"}`),
			RequestID: "req-1", TraceID: "trace-1",
			OccurredAt: time.Date(2026, 1, 2, 3, 4, 5, 123456000, time.UTC).Add(time.Duration(i) * time.Second),
			PrevHash:   prev,
		}
		h, err := Hash(e)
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
	report := VerifyEvents(events, 5, head)
	if !report.OK || report.Checked != 5 || report.FirstBrokenSeq != 0 {
		t.Fatalf("%+v", report)
	}
	if empty := VerifyEvents(nil, 0, GenesisHash); !empty.OK || empty.Checked != 0 {
		t.Fatalf("empty chain: %+v", empty)
	}
}

func TestHashIsCanonicalAndStable(t *testing.T) {
	events, _ := build(t, 1)
	a := events[0]
	b := a
	// Same JSON, different key order and whitespace, as jsonb would return it.
	b.Before = json.RawMessage(`{ "n": 1.50, "status": "PENDING" }`)
	b.OccurredAt = a.OccurredAt.In(time.FixedZone("x", 3600))
	ha, _ := Hash(a)
	hb, _ := Hash(b)
	if ha != hb {
		t.Fatalf("hash depends on JSON formatting: %s vs %s", ha, hb)
	}
	b.After = json.RawMessage(`{"status":"REJECTED"}`)
	if hc, _ := Hash(b); hc == ha {
		t.Fatal("hash ignores after state")
	}
	if len(ha) != 64 {
		t.Fatalf("hash length %d", len(ha))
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
			e[1].Hash, _ = Hash(e[1])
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
			report := VerifyEvents(tc.mutate(events), 5, head)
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
	events, head := build(t, 3)
	if r := VerifyEvents(events, 3, strings.Repeat("a", 64)); r.OK || r.FirstBrokenSeq != 4 {
		t.Fatalf("altered head hash: %+v", r)
	}
	_ = head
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
	e := Event{Before: json.RawMessage(`{bad`)}
	if _, err := Hash(e); err == nil {
		t.Fatal("hash of invalid state succeeded")
	}
	v := NewVerifier()
	if v.Add(Event{Seq: 1, PrevHash: GenesisHash, Before: json.RawMessage(`{bad`)}) {
		t.Fatal("verifier accepted a non-canonical event")
	}
	if v.Add(Event{Seq: 2}) {
		t.Fatal("verifier continued after a break")
	}
}

func TestNewRejectsUnsafeSchema(t *testing.T) {
	defer func() {
		if recover() == nil {
			t.Fatal("unsafe schema name accepted")
		}
	}()
	New("kyc; DROP TABLE x")
}

func TestOperatorActor(t *testing.T) {
	a := Operator(7, "r", "t")
	if a.ID != 7 || len(a.Roles) != 1 || a.Roles[0] != "operator" || a.RequestID != "r" || a.TraceID != "t" {
		t.Fatalf("%+v", a)
	}
}
