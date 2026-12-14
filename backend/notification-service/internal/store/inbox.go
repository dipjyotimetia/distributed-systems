package store

import (
	"context"
	"slices"
	"time"

	"go.mongodb.org/mongo-driver/v2/bson"
	"go.mongodb.org/mongo-driver/v2/mongo"
	"go.mongodb.org/mongo-driver/v2/mongo/options"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
)

const inboxWindow = 1000

type readReceipt struct {
	UserID string    `bson:"userid"`
	Key    string    `bson:"key"`
	ReadAt time.Time `bson:"readAt"`
}

// MarkRead records read receipts for the customer's inbox. An empty id list marks the latest
// inboxWindow notifications. A requested id that is not in that window is rejected and nothing is written.
// Repeating a receipt keeps the original read time.
func (s *MongoStore) MarkRead(ctx context.Context, userID string, ids []string) (marked int, unread int, missing bool, err error) {
	events, err := s.eventsForUser(ctx, userID, inboxWindow)
	if err != nil {
		return 0, 0, false, err
	}
	keys, missing := readTargets(events, ids)
	if missing {
		return 0, 0, true, nil
	}
	receipts, err := s.readReceipts(ctx, userID)
	if err != nil {
		return 0, 0, false, err
	}
	now := time.Now().UTC()
	for _, key := range keys {
		if _, exists := receipts[key]; exists {
			continue
		}
		if err := s.insertReceipt(ctx, userID, key, now); err != nil {
			return 0, 0, false, err
		}
		receipts[key] = now
	}
	return len(keys), countUnread(events, receipts), false, nil
}

func (s *MongoStore) UnreadCount(ctx context.Context, userID string) (int, error) {
	events, err := s.eventsForUser(ctx, userID, inboxWindow)
	if err != nil || len(events) == 0 {
		return 0, err
	}
	receipts, err := s.readReceipts(ctx, userID)
	if err != nil {
		return 0, err
	}
	return countUnread(events, receipts), nil
}

func (s *MongoStore) readReceipts(ctx context.Context, userID string) (map[string]time.Time, error) {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	cursor, err := s.reads.Find(ctx, bson.D{{Key: "userid", Value: userID}})
	if err != nil {
		return nil, err
	}
	var docs []readReceipt
	if err := cursor.All(ctx, &docs); err != nil {
		return nil, err
	}
	receipts := make(map[string]time.Time, len(docs))
	for _, doc := range docs {
		receipts[doc.Key] = doc.ReadAt
	}
	return receipts, nil
}

func (s *MongoStore) insertReceipt(ctx context.Context, userID, key string, at time.Time) error {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	_, err := s.reads.UpdateOne(ctx,
		bson.D{{Key: "userid", Value: userID}, {Key: "key", Value: key}},
		bson.D{{Key: "$setOnInsert", Value: readReceipt{UserID: userID, Key: key, ReadAt: at}}},
		options.UpdateOne().SetUpsert(true))
	if mongo.IsDuplicateKeyError(err) {
		return nil
	}
	return err
}

func annotateInbox(events []*consumer.TransactionEvent, receipts map[string]time.Time) {
	for _, evt := range events {
		evt.InboxID = evt.NotificationID()
		evt.Read = false
		evt.ReadAt = nil
		if at, ok := receipts[evt.InboxID]; ok && evt.InboxID != "" {
			evt.Read = true
			readAt := at.UTC()
			evt.ReadAt = &readAt
		}
	}
}

func readTargets(events []*consumer.TransactionEvent, ids []string) (keys []string, missing bool) {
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
	if len(ids) == 0 {
		slices.Sort(all)
		return all, false
	}
	for _, id := range ids {
		if _, ok := known[id]; !ok {
			return nil, true
		}
	}
	return append([]string(nil), ids...), false
}

func countUnread(events []*consumer.TransactionEvent, receipts map[string]time.Time) int {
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
	return unread
}
