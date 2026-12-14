package store

import (
	"context"
	"fmt"
	"slices"
	"strconv"
	"time"

	"go.mongodb.org/mongo-driver/v2/bson"
	"go.mongodb.org/mongo-driver/v2/mongo"
	"go.mongodb.org/mongo-driver/v2/mongo/options"
	"go.mongodb.org/mongo-driver/v2/mongo/writeconcern"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/notify"
)

type MongoStore struct {
	coll       *mongo.Collection
	payments   *mongo.Collection
	quarantine *mongo.Collection
	reads      *mongo.Collection
}

type quarantineDocument struct {
	Topic     string    `bson:"topic"`
	Partition int32     `bson:"partition"`
	Offset    int64     `bson:"offset"`
	Key       string    `bson:"key,omitempty"`
	Value     string    `bson:"value"`
	Reason    string    `bson:"reason"`
	CreatedAt time.Time `bson:"createdAt"`
}

func NewMongoStore(ctx context.Context, uri, db, collection string) (*MongoStore, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	client, err := mongo.Connect(options.Client().ApplyURI(uri).SetWriteConcern(writeconcern.Journaled()))
	if err != nil {
		return nil, err
	}
	if err := client.Ping(ctx, nil); err != nil {
		_ = client.Disconnect(context.Background())
		return nil, err
	}

	coll := client.Database(db).Collection(collection)

	// Indexes for query patterns
	_, err = coll.Indexes().CreateMany(ctx, []mongo.IndexModel{
		{Keys: bson.D{{Key: "transactionid", Value: 1}, {Key: "status", Value: 1}}, Options: options.Index().SetUnique(true)},
		{Keys: bson.D{{Key: "userid", Value: 1}, {Key: "timestamp", Value: -1}}},
		{Keys: bson.D{{Key: "timestamp", Value: -1}}},
	})

	if err != nil {
		_ = client.Disconnect(context.Background())
		return nil, fmt.Errorf("create notification indexes: %w", err)
	}
	payments := client.Database(db).Collection(collection + "_payments")
	if _, err := payments.Indexes().CreateMany(ctx, []mongo.IndexModel{
		{Keys: bson.D{{Key: "eventid", Value: 1}}, Options: options.Index().SetUnique(true)},
		{Keys: bson.D{{Key: "userid", Value: 1}, {Key: "timestamp", Value: -1}}},
		{Keys: bson.D{{Key: "timestamp", Value: -1}}},
	}); err != nil {
		_ = client.Disconnect(context.Background())
		return nil, fmt.Errorf("create payment notification index: %w", err)
	}
	quarantine := client.Database(db).Collection(collection + "_quarantine")
	if _, err := quarantine.Indexes().CreateOne(ctx, mongo.IndexModel{
		Keys:    bson.D{{Key: "topic", Value: 1}, {Key: "partition", Value: 1}, {Key: "offset", Value: 1}},
		Options: options.Index().SetUnique(true),
	}); err != nil {
		_ = client.Disconnect(context.Background())
		return nil, fmt.Errorf("create quarantine index: %w", err)
	}
	store := &MongoStore{coll: coll, payments: payments, quarantine: quarantine, reads: client.Database(db).Collection(collection + "_reads")}
	if _, err := store.reads.Indexes().CreateOne(ctx, mongo.IndexModel{
		Keys:    bson.D{{Key: "userid", Value: 1}, {Key: "key", Value: 1}},
		Options: options.Index().SetUnique(true),
	}); err != nil {
		_ = client.Disconnect(context.Background())
		return nil, fmt.Errorf("create read receipt index: %w", err)
	}
	for _, collection := range []*mongo.Collection{coll, payments} {
		if err := createDeliveryIndexes(ctx, collection); err != nil {
			_ = client.Disconnect(context.Background())
			return nil, fmt.Errorf("create delivery indexes: %w", err)
		}
	}
	return store, nil
}

func (s *MongoStore) Quarantine(ctx context.Context, topic string, partition int32, offset int64, key, value []byte, reason string) error {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	_, err := s.quarantine.InsertOne(ctx, quarantineDocument{
		Topic:     topic,
		Partition: partition,
		Offset:    offset,
		Key:       string(key),
		Value:     string(value),
		Reason:    reason,
		CreatedAt: time.Now().UTC(),
	})
	if mongo.IsDuplicateKeyError(err) {
		return nil
	}
	return err
}

func (s *MongoStore) Insert(ctx context.Context, evt *consumer.TransactionEvent) (bool, error) {
	collection := s.coll
	if evt.PaymentID != "" {
		collection = s.payments
	}
	deliveries := make(map[string]delivery, len(notify.Channels))
	notifier := notify.NewNotifier()
	for _, channel := range notify.Channels {
		state := "PENDING"
		if !notifier.Configured(channel) {
			state = "SKIPPED"
		}
		deliveries[channel] = delivery{State: state, DueAt: time.Now().UTC()}
	}
	_, err := collection.InsertOne(ctx, eventDocument{TransactionEvent: *evt, Deliveries: deliveries})
	if mongo.IsDuplicateKeyError(err) {
		return false, nil
	}
	return err == nil, err
}

func (s *MongoStore) eventsForUser(ctx context.Context, userID string, n int) ([]*consumer.TransactionEvent, error) {
	id, err := strconv.ParseInt(userID, 10, 64)
	if err != nil || id <= 0 {
		return nil, nil
	}
	return s.read(ctx, bson.D{{Key: "userid", Value: bson.D{{Key: "$in", Value: bson.A{id, userID}}}}}, n)
}

func (s *MongoStore) read(ctx context.Context, filter bson.D, n int) ([]*consumer.TransactionEvent, error) {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	opts := options.Find().SetSort(bson.D{{Key: "timestamp", Value: -1}}).SetLimit(int64(n))
	var combined []*consumer.TransactionEvent
	for _, collection := range []*mongo.Collection{s.coll, s.payments} {
		cursor, err := collection.Find(ctx, filter, opts)
		if err != nil {
			return nil, err
		}
		var docs []eventDocument
		if err := cursor.All(ctx, &docs); err != nil {
			return nil, err
		}
		for i := range docs {
			combined = append(combined, published(docs[i]))
		}
	}
	slices.SortStableFunc(combined, func(a, b *consumer.TransactionEvent) int {
		return b.Timestamp.Compare(a.Timestamp)
	})
	return combined[:min(n, len(combined))], nil
}

func (s *MongoStore) ForUser(ctx context.Context, userID string, n int) ([]*consumer.TransactionEvent, error) {
	events, err := s.eventsForUser(ctx, userID, n)
	if err != nil || len(events) == 0 {
		return events, err
	}
	receipts, err := s.readReceipts(ctx, userID)
	if err != nil {
		return nil, err
	}
	annotateInbox(events, receipts)
	return events, nil
}
