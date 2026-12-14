package store

import (
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
)

func TestReadTargetsRejectUnknownIDsAndMarkTheWindow(t *testing.T) {
	events := []*consumer.TransactionEvent{
		{EventID: "a", TransactionID: "1", Status: "COMPLETED"},
		{EventID: "b", TransactionID: "2", Status: "COMPLETED"},
		{Status: "COMPLETED"},
	}
	keys, missing := readTargets(events, []string{"event:a"})
	if missing || len(keys) != 1 || keys[0] != "event:a" {
		t.Fatalf("one id: %v missing=%v", keys, missing)
	}
	if _, missing := readTargets(events, []string{"event:missing"}); !missing {
		t.Fatal("unknown id was accepted")
	}
	all, missing := readTargets(events, nil)
	if missing || len(all) != 2 || all[0] != "event:a" || all[1] != "event:b" {
		t.Fatalf("mark all: %v missing=%v", all, missing)
	}
	receipts := map[string]time.Time{"event:a": time.Now().UTC()}
	if countUnread(events, receipts) != 2 {
		t.Fatalf("unread = %d", countUnread(events, receipts))
	}
	annotateInbox(events[:1], receipts)
	if !events[0].Read || events[0].InboxID != "event:a" || events[0].ReadAt == nil {
		t.Fatalf("annotated %+v", events[0])
	}
}
