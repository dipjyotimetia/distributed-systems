// Package recording is the on-disk format shared by record and replay: one JSON object per line.
package recording

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"regexp"
	"sync"
	"time"
)

// Version is bumped when an older replayer could misread a newer file.
const Version = 1

// Entry is one line. Exactly one of Header, HTTP and Kafka is set.
type Entry struct {
	Header *Header `json:"header,omitempty"`
	HTTP   *HTTP   `json:"http,omitempty"`
	Kafka  *Kafka  `json:"kafka,omitempty"`
}

type Header struct {
	Version   int       `json:"version"`
	StartedAt time.Time `json:"startedAt"`
}

// HTTP is one request with everything that changes between runs (ids, names, keys, dates,
// credentials) stored as a ${...} template, plus the response it got. See client.Var.
type HTTP struct {
	Seq int64 `json:"seq"`
	// StartMs and OffsetMs are when the request was sent and answered, from the start of the recording.
	StartMs  int64 `json:"startMs"`
	OffsetMs int64 `json:"offsetMs"`
	// Group is the journey the request belongs to. A journey sends one request at a time.
	Group     int64             `json:"group"`
	Session   string            `json:"session"`
	Operation string            `json:"operation"`
	Path      map[string]string `json:"path,omitempty"`
	Query     map[string]string `json:"query,omitempty"`
	Headers   map[string]string `json:"headers,omitempty"`
	Encoding  string            `json:"encoding,omitempty"`
	Body      any               `json:"body,omitempty"`
	// Until is set when the caller polled: the replay polls for the same condition
	// instead of repeating however many requests the original run needed.
	Until    *Condition `json:"until,omitempty"`
	Status   int        `json:"status"`
	Response any        `json:"response,omitempty"`
}

// Condition is met when the value at Path in the response is one of Values,
// or is present and not empty when Values is empty.
type Condition struct {
	Path   string   `json:"path"`
	Values []string `json:"values,omitempty"`
}

// Kafka is one record exactly as it was on the topic. The schema text travels with it because a
// schema id only has a meaning inside the registry that issued it.
type Kafka struct {
	OffsetMs  int64         `json:"offsetMs"`
	Topic     string        `json:"topic"`
	Partition int32         `json:"partition"`
	Offset    int64         `json:"offset"`
	Key       []byte        `json:"key,omitempty"`
	Value     []byte        `json:"value,omitempty"`
	Headers   []KafkaHeader `json:"headers,omitempty"`
	Timestamp time.Time     `json:"timestamp"`
	Schema    string        `json:"schema,omitempty"`
	// Decoded is for people and for comparing runs; replay publishes Value.
	Decoded map[string]any `json:"decoded,omitempty"`
}

type KafkaHeader struct {
	Key   string `json:"key"`
	Value []byte `json:"value"`
}

// Writer appends entries. It is safe for concurrent use.
type Writer struct {
	mu    sync.Mutex
	buf   *bufio.Writer
	enc   *json.Encoder
	start time.Time
	http  int
	kafka int
	err   error
}

func NewWriter(w io.Writer) *Writer {
	buf := bufio.NewWriter(w)
	enc := json.NewEncoder(buf)
	enc.SetEscapeHTML(false)
	writer := &Writer{buf: buf, enc: enc, start: time.Now()}
	writer.write(Entry{Header: &Header{Version: Version, StartedAt: writer.start.UTC()}})
	return writer
}

// HTTP writes a request that was sent at started and has just been answered.
func (w *Writer) HTTP(h HTTP, started time.Time) {
	h.StartMs = started.Sub(w.start).Milliseconds()
	h.OffsetMs = time.Since(w.start).Milliseconds()
	h.Response = Redact(h.Response)
	w.write(Entry{HTTP: &h})
}

func (w *Writer) Kafka(k Kafka) {
	k.OffsetMs = time.Since(w.start).Milliseconds()
	w.write(Entry{Kafka: &k})
}

func (w *Writer) write(e Entry) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.err != nil {
		return
	}
	if w.err = w.enc.Encode(e); w.err != nil {
		return
	}
	if e.HTTP != nil {
		w.http++
	}
	if e.Kafka != nil {
		w.kafka++
	}
}

// Flush writes buffered lines and reports how many HTTP and Kafka entries were written,
// or the first error met on the way.
func (w *Writer) Flush() (httpCount, kafkaCount int, err error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.err == nil {
		w.err = w.buf.Flush()
	}
	return w.http, w.kafka, w.err
}

// Read loads a whole recording.
func Read(r io.Reader) ([]Entry, error) {
	dec := json.NewDecoder(r)
	dec.UseNumber()
	var entries []Entry
	for {
		var e Entry
		if err := dec.Decode(&e); err == io.EOF {
			break
		} else if err != nil {
			return nil, fmt.Errorf("entry %d: %w", len(entries)+1, err)
		}
		entries = append(entries, e)
	}
	if len(entries) == 0 || entries[0].Header == nil {
		return nil, fmt.Errorf("not a simulation recording: the first line has no header")
	}
	if v := entries[0].Header.Version; v != Version {
		return nil, fmt.Errorf("recording version %d is not supported, want %d", v, Version)
	}
	return entries[1:], nil
}

const redacted = "[redacted]"

var secretKey = regexp.MustCompile(`(?i)(token|secret|password|authorization|jwt)$`)

// Redact returns v with the value of every credential-like key replaced.
func Redact(v any) any {
	switch v := v.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		for key, value := range v {
			if _, isString := value.(string); isString && secretKey.MatchString(key) {
				out[key] = redacted
			} else {
				out[key] = Redact(value)
			}
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i := range v {
			out[i] = Redact(v[i])
		}
		return out
	default:
		return v
	}
}
