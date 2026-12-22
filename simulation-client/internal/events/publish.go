package events

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sr"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
)

// Headers added to every republished record, so a replay can always be told from the original.
const (
	ReplayHeader    = "x-simulation-replay"
	ReplayedFromKey = "x-simulation-source"
)

// Publisher republishes recorded records.
type Publisher struct {
	client   *kgo.Client
	admin    *kadm.Client
	registry *sr.Client
	ids      map[string]int
}

func NewPublisher(cfg config.Kafka) (*Publisher, error) {
	opts, err := clientOptions(cfg)
	if err != nil {
		return nil, err
	}
	client, err := kgo.NewClient(append(opts,
		kgo.RequiredAcks(kgo.AllISRAcks()),
		// The bank's producers do not compress, and not all of its consumers can read snappy, which
		// is this library's default. A replay must be readable by whatever read the original.
		kgo.ProducerBatchCompression(kgo.NoCompression()))...)
	if err != nil {
		return nil, err
	}
	schemas, err := registry(cfg.SchemaRegistryURL)
	if err != nil {
		client.Close()
		return nil, err
	}
	return &Publisher{client: client, admin: kadm.NewClient(client), registry: schemas, ids: map[string]int{}}, nil
}

func (p *Publisher) Close() { p.client.Close() }

// Options control a Kafka replay.
type Options struct {
	// RunID marks the records of this replay.
	RunID string
	// Speed multiplies the recorded pace; 0 publishes as fast as the brokers accept.
	Speed float64
	// Topics limits the replay; empty replays all of them.
	Topics []string
	// Suffix is added to every topic name, to replay beside the live topics.
	Suffix string
}

// Publish sends the records in their recorded order, with the same key, value and headers, and
// returns how many went to each topic. Avro values get the id their schema has in the target
// registry, because ids are not portable between registries.
func (p *Publisher) Publish(ctx context.Context, records []recording.Kafka, opts Options) (map[string]int, error) {
	started := time.Now()
	counts := map[string]int{}
	var first int64
	for i, record := range records {
		if len(opts.Topics) > 0 && !slices.Contains(opts.Topics, record.Topic) {
			continue
		}
		if len(counts) == 0 {
			first = record.OffsetMs
		}
		if opts.Speed > 0 {
			due := started.Add(time.Duration(float64(record.OffsetMs-first)/opts.Speed) * time.Millisecond)
			select {
			case <-ctx.Done():
				return counts, ctx.Err()
			case <-time.After(time.Until(due)):
			}
		}
		topic := record.Topic + opts.Suffix
		value, err := p.value(ctx, topic, record)
		if err != nil {
			return counts, fmt.Errorf("record %d of %s: %w", i+1, record.Topic, err)
		}
		out := &kgo.Record{Topic: topic, Key: record.Key, Value: value}
		for _, h := range record.Headers {
			out.Headers = append(out.Headers, kgo.RecordHeader{Key: h.Key, Value: h.Value})
		}
		source := record.Topic + "/" + strconv.Itoa(int(record.Partition)) + "/" + strconv.FormatInt(record.Offset, 10)
		out.Headers = append(out.Headers, kgo.RecordHeader{Key: ReplayHeader, Value: []byte(opts.RunID)},
			kgo.RecordHeader{Key: ReplayedFromKey, Value: []byte(source)})
		if err := p.client.ProduceSync(ctx, out).FirstErr(); err != nil {
			return counts, fmt.Errorf("publish to %s: %w", topic, err)
		}
		counts[topic]++
	}
	return counts, nil
}

func (p *Publisher) value(ctx context.Context, topic string, record recording.Kafka) ([]byte, error) {
	if record.Schema == "" {
		return record.Value, nil // JSON, a tombstone, or a deliberately bad record: sent byte for byte
	}
	if len(record.Value) < 5 {
		return nil, errors.New("the Avro value is shorter than its header")
	}
	if p.registry == nil {
		return nil, errors.New("the recording has Avro records, so SCHEMA_REGISTRY_URL is required")
	}
	subject := topic + "-value"
	id, ok := p.ids[subject+record.Schema]
	if !ok {
		registered, err := p.registry.CreateSchema(ctx, subject, sr.Schema{Schema: record.Schema})
		if err != nil {
			return nil, fmt.Errorf("register the schema of %s: %w", subject, err)
		}
		id = registered.ID
		p.ids[subject+record.Schema] = id
	}
	value := slices.Clone(record.Value)
	binary.BigEndian.PutUint32(value[1:5], uint32(id))
	return value, nil
}

// EnsureTopics creates the missing topics a suffixed replay needs.
func (p *Publisher) EnsureTopics(ctx context.Context, topics []string) error {
	existing, err := p.admin.ListTopics(ctx, topics...)
	if err != nil {
		return err
	}
	for _, topic := range topics {
		if existing.Has(topic) {
			continue
		}
		created, err := p.admin.CreateTopic(ctx, 1, -1, nil, topic)
		if err = errors.Join(err, created.Err); err != nil {
			return fmt.Errorf("create topic %s: %w", topic, err)
		}
		slog.Info("created topic", "topic", topic)
	}
	return nil
}

// WaitConsumed waits until each group has committed everything now on the topics it reads.
func (p *Publisher) WaitConsumed(ctx context.Context, groups, topics []string, timeout time.Duration) error {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	ends, err := p.admin.ListEndOffsets(ctx, topics...)
	if err != nil {
		return err
	}
	for {
		waiting := ""
		for _, group := range groups {
			committed, err := p.admin.FetchOffsets(ctx, group)
			if err != nil {
				return fmt.Errorf("read the offsets of group %s: %w", group, err)
			}
			behind, reads := lag(ends, committed)
			if !reads {
				return fmt.Errorf("group %s has never read %s", group, strings.Join(topics, ", "))
			}
			if behind > 0 {
				waiting = fmt.Sprintf("group %s is still %d records behind", group, behind)
			}
		}
		if waiting == "" {
			return nil
		}
		select {
		case <-ctx.Done():
			return fmt.Errorf("%s after %s", waiting, timeout)
		case <-time.After(200 * time.Millisecond):
		}
	}
}

// lag counts the records a group has not committed. Topics it has no offsets for are topics it
// does not read; reads is false when that is all of them.
func lag(ends kadm.ListedOffsets, committed kadm.OffsetResponses) (behind int64, reads bool) {
	ends.Each(func(end kadm.ListedOffset) {
		if len(committed[end.Topic]) == 0 {
			return
		}
		reads = true
		at := int64(0)
		if c, ok := committed.Lookup(end.Topic, end.Partition); ok {
			at = max(c.At, 0)
		}
		behind += max(end.Offset-at, 0)
	})
	return behind, reads
}
