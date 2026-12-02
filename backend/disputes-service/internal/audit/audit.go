// Package audit is a tamper-evident, append-only audit log kept in the owning
// service's own schema. Every event carries the hash of the previous event, and
// its own hash is HMAC-SHA256 (keyed with AUDIT_HMAC_KEY, which is never stored in
// the database) over the canonical JSON of the event, which includes prev_hash. A
// change, removal or reordering of any event therefore breaks the chain from that
// point on, and someone who only holds the database credentials cannot recompute
// it. Appends run inside the caller's transaction so an action and its audit event
// commit or roll back together.
//
// The same package is kept (byte for byte, apart from ddl.go) in kyc-service and
// disputes-service because each service is its own Go module with its own chain.
package audit

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"sync"
	"time"

	"go.opentelemetry.io/otel/trace"
)

// GenesisHash is the prev_hash of the first event in a chain.
var GenesisHash = strings.Repeat("0", 64)

// AlgHMACSHA256V1 identifies the current hash algorithm. It is stored in every
// row and covered by the hash, so a future algorithm can be introduced while
// older rows stay verifiable (the verifier dispatches on the stored value).
const AlgHMACSHA256V1 = "hmac-sha256-v1"

// MinKeyBytes is the shortest accepted AUDIT_HMAC_KEY.
const MinKeyBytes = 32

// timeLayout is the fixed timestamp encoding used for hashing. It has
// microsecond precision because that is what PostgreSQL stores.
const timeLayout = "2006-01-02T15:04:05.000000Z07:00"

// Actor identifies who performed an action.
type Actor struct {
	ID        int64
	Roles     []string
	RequestID string
	TraceID   string
}

// Operator returns an Actor for an allowlisted operator.
func Operator(id int64, requestID, traceID string) Actor {
	return Actor{ID: id, Roles: []string{"operator"}, RequestID: requestID, TraceID: traceID}
}

// System returns the Actor for automated transitions (no human operator).
func System() Actor { return Actor{ID: 0, Roles: []string{"system"}} }

// Entry is what a caller supplies to Append. Before and After are marshalled to
// JSON (nil is recorded as null). Floating-point numbers are rejected because
// their JSON text does not survive a PostgreSQL jsonb round trip reliably; use
// integers (for example minor units) or strings.
type Entry struct {
	Actor       Actor
	Action      string
	SubjectType string
	SubjectID   string
	Before      any
	After       any
}

// Event is one stored audit row.
type Event struct {
	Seq         int64           `json:"seq"`
	HashAlg     string          `json:"hashAlg"`
	ActorID     int64           `json:"actorId"`
	ActorRoles  []string        `json:"actorRoles"`
	Action      string          `json:"action"`
	SubjectType string          `json:"subjectType"`
	SubjectID   string          `json:"subjectId"`
	Before      json.RawMessage `json:"before"`
	After       json.RawMessage `json:"after"`
	RequestID   string          `json:"requestId"`
	TraceID     string          `json:"traceId"`
	OccurredAt  time.Time       `json:"occurredAt"`
	PrevHash    string          `json:"prevHash"`
	Hash        string          `json:"hash"`
}

// Report is the result of verifying a chain.
type Report struct {
	OK             bool      `json:"ok"`
	Checked        int64     `json:"checked"`
	FirstBrokenSeq int64     `json:"firstBrokenSeq,omitempty"`
	Reason         string    `json:"reason,omitempty"`
	VerifiedAt     time.Time `json:"verifiedAt"`
}

// Canonical re-encodes JSON with sorted object keys and no insignificant
// whitespace, preserving number literals. Empty input is the JSON null.
func Canonical(raw []byte) ([]byte, error) {
	if len(bytes.TrimSpace(raw)) == 0 {
		return []byte("null"), nil
	}
	value, err := decode(raw)
	if err != nil {
		return nil, err
	}
	return json.Marshal(value)
}

func decode(raw []byte) (any, error) {
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	var value any
	if err := decoder.Decode(&value); err != nil {
		return nil, err
	}
	if decoder.More() {
		return nil, errors.New("audit: trailing data after JSON value")
	}
	return value, nil
}

// rejectFloats fails when the JSON contains a non-integer number literal.
func rejectFloats(value any) error {
	switch v := value.(type) {
	case json.Number:
		if strings.ContainsAny(v.String(), ".eE") {
			return fmt.Errorf("audit: floating-point value %s is not allowed in audit state; use integer minor units or a string", v)
		}
	case map[string]any:
		for _, item := range v {
			if err := rejectFloats(item); err != nil {
				return err
			}
		}
	case []any:
		for _, item := range v {
			if err := rejectFloats(item); err != nil {
				return err
			}
		}
	}
	return nil
}

// hashInput is the canonical row. Field order is part of the hash format.
type hashInput struct {
	Seq         int64           `json:"seq"`
	HashAlg     string          `json:"hashAlg"`
	ActorID     int64           `json:"actorId"`
	ActorRoles  []string        `json:"actorRoles"`
	Action      string          `json:"action"`
	SubjectType string          `json:"subjectType"`
	SubjectID   string          `json:"subjectId"`
	Before      json.RawMessage `json:"before"`
	After       json.RawMessage `json:"after"`
	RequestID   string          `json:"requestId"`
	TraceID     string          `json:"traceId"`
	OccurredAt  string          `json:"occurredAt"`
	PrevHash    string          `json:"prevHash"`
}

// Hash computes the keyed event hash from the event content, its hash algorithm
// and PrevHash. The Hash field is ignored.
func Hash(key []byte, e Event) (string, error) {
	if e.HashAlg != AlgHMACSHA256V1 {
		return "", fmt.Errorf("audit: unsupported hash algorithm %q", e.HashAlg)
	}
	before, err := Canonical(e.Before)
	if err != nil {
		return "", fmt.Errorf("audit: before state: %w", err)
	}
	after, err := Canonical(e.After)
	if err != nil {
		return "", fmt.Errorf("audit: after state: %w", err)
	}
	roles := e.ActorRoles
	if roles == nil {
		roles = []string{}
	}
	body, err := json.Marshal(hashInput{
		Seq: e.Seq, HashAlg: e.HashAlg, ActorID: e.ActorID, ActorRoles: roles, Action: e.Action,
		SubjectType: e.SubjectType, SubjectID: e.SubjectID, Before: before, After: after,
		RequestID: e.RequestID, TraceID: e.TraceID,
		OccurredAt: e.OccurredAt.UTC().Truncate(time.Microsecond).Format(timeLayout),
		PrevHash:   e.PrevHash,
	})
	if err != nil {
		return "", err
	}
	mac := hmac.New(sha256.New, key)
	mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil)), nil
}

// Verifier recomputes a chain one event at a time, in sequence order.
type Verifier struct {
	key      []byte
	prevSeq  int64
	prevHash string
	report   Report
}

func NewVerifier(key []byte) *Verifier {
	return &Verifier{key: key, prevHash: GenesisHash, report: Report{OK: true}}
}

func (v *Verifier) broken(seq int64, reason string) bool {
	v.report.OK = false
	v.report.FirstBrokenSeq = seq
	v.report.Reason = reason
	return false
}

// Add checks the next event and reports whether the chain is still intact.
func (v *Verifier) Add(e Event) bool {
	if !v.report.OK {
		return false
	}
	switch {
	case e.Seq != v.prevSeq+1:
		return v.broken(e.Seq, fmt.Sprintf("sequence gap: expected %d, found %d (event removed or reordered)", v.prevSeq+1, e.Seq))
	case e.PrevHash != v.prevHash:
		return v.broken(e.Seq, "prev_hash does not match the previous event hash")
	}
	want, err := Hash(v.key, e)
	if err != nil {
		return v.broken(e.Seq, "event cannot be verified: "+err.Error())
	}
	if !hmac.Equal([]byte(e.Hash), []byte(want)) {
		return v.broken(e.Seq, "hash does not match the event content (event modified)")
	}
	v.prevSeq, v.prevHash = e.Seq, e.Hash
	v.report.Checked++
	return true
}

// Finish compares the last verified event with the chain head, which catches
// events removed from the end of the chain.
func (v *Verifier) Finish(headSeq int64, headHash string) Report {
	if v.report.OK && (headSeq != v.prevSeq || headHash != v.prevHash) {
		v.broken(v.prevSeq+1, fmt.Sprintf("chain head (seq %d) does not match the last event (seq %d): tail removed or head altered", headSeq, v.prevSeq))
	}
	v.report.VerifiedAt = time.Now().UTC()
	return v.report
}

// VerifyEvents verifies an in-memory chain against the chain head.
func VerifyEvents(key []byte, events []Event, headSeq int64, headHash string) Report {
	v := NewVerifier(key)
	for _, e := range events {
		if !v.Add(e) {
			break
		}
	}
	return v.Finish(headSeq, headHash)
}

var schemaName = regexp.MustCompile(`^[a-z_][a-z0-9_]*$`)

// Log reads and appends the audit chain stored in one schema.
type Log struct {
	schema string
	key    []byte
}

// New returns the log for a service schema (for example "kyc") that hashes with
// key. The key must be at least MinKeyBytes long and must not be stored in the
// database the log writes to.
func New(schema string, key []byte) (Log, error) {
	if !schemaName.MatchString(schema) {
		panic("audit: invalid schema name " + schema)
	}
	if len(key) < MinKeyBytes {
		return Log{}, fmt.Errorf("AUDIT_HMAC_KEY of at least %d bytes is required for the audit log", MinKeyBytes)
	}
	return Log{schema: schema, key: key}, nil
}

// Querier is satisfied by *sql.DB, *sql.Tx and *sql.Conn.
type Querier interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

// Append adds an event to the chain inside tx. It locks the chain head row, so
// concurrent appends are serialised and the chain is linear; the lock is held
// until tx commits or rolls back.
func (l Log) Append(ctx context.Context, tx *sql.Tx, entry Entry) (Event, error) {
	var headSeq int64
	var headHash string
	if err := tx.QueryRowContext(ctx, `SELECT seq, hash FROM `+l.schema+`.audit_chain_head WHERE id=1 FOR UPDATE`).Scan(&headSeq, &headHash); err != nil {
		return Event{}, fmt.Errorf("audit: lock chain head: %w", err)
	}
	before, err := marshalState(entry.Before)
	if err != nil {
		return Event{}, err
	}
	after, err := marshalState(entry.After)
	if err != nil {
		return Event{}, err
	}
	roles := entry.Actor.Roles
	if roles == nil {
		roles = []string{}
	}
	event := Event{
		Seq: headSeq + 1, HashAlg: AlgHMACSHA256V1, ActorID: entry.Actor.ID, ActorRoles: roles, Action: entry.Action,
		SubjectType: entry.SubjectType, SubjectID: entry.SubjectID, Before: before, After: after,
		RequestID: entry.Actor.RequestID, TraceID: entry.Actor.TraceID,
		OccurredAt: time.Now().UTC().Truncate(time.Microsecond), PrevHash: headHash,
	}
	if event.Hash, err = Hash(l.key, event); err != nil {
		return Event{}, err
	}
	rolesJSON, _ := json.Marshal(roles)
	if _, err := tx.ExecContext(ctx, `INSERT INTO `+l.schema+`.audit_events
		(seq, hash_alg, actor_id, actor_roles, action, subject_type, subject_id, before_state, after_state,
		 request_id, trace_id, occurred_at, prev_hash, hash)
		VALUES ($1,$2,$3,$4::jsonb,$5,$6,$7,$8::jsonb,$9::jsonb,$10,$11,$12,$13,$14)`,
		event.Seq, event.HashAlg, event.ActorID, string(rolesJSON), event.Action, event.SubjectType, event.SubjectID,
		string(before), string(after), event.RequestID, event.TraceID, event.OccurredAt, event.PrevHash, event.Hash); err != nil {
		return Event{}, fmt.Errorf("audit: insert event: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `UPDATE `+l.schema+`.audit_chain_head SET seq=$1, hash=$2 WHERE id=1`, event.Seq, event.Hash); err != nil {
		return Event{}, fmt.Errorf("audit: advance chain head: %w", err)
	}
	return event, nil
}

// Record appends one event in its own transaction, for outcomes that have no
// business transaction to join (for example a refused self-approval).
func (l Log) Record(ctx context.Context, db *sql.DB, entry Entry) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := l.Append(ctx, tx, entry); err != nil {
		return err
	}
	return tx.Commit()
}

func marshalState(value any) ([]byte, error) {
	if value == nil {
		return []byte("null"), nil
	}
	raw, err := json.Marshal(value)
	if err != nil {
		return nil, fmt.Errorf("audit: marshal state: %w", err)
	}
	decoded, err := decode(raw)
	if err != nil {
		return nil, err
	}
	if err := rejectFloats(decoded); err != nil {
		return nil, err
	}
	return json.Marshal(decoded)
}

const columns = `seq, hash_alg, actor_id, actor_roles::text, action, subject_type, subject_id, coalesce(before_state::text,'null'),
	coalesce(after_state::text,'null'), request_id, trace_id, occurred_at, prev_hash, hash`

func scan(rows *sql.Rows) (Event, error) {
	var e Event
	var roles, before, after string
	if err := rows.Scan(&e.Seq, &e.HashAlg, &e.ActorID, &roles, &e.Action, &e.SubjectType, &e.SubjectID, &before, &after,
		&e.RequestID, &e.TraceID, &e.OccurredAt, &e.PrevHash, &e.Hash); err != nil {
		return e, err
	}
	if err := json.Unmarshal([]byte(roles), &e.ActorRoles); err != nil {
		return e, err
	}
	e.Before, e.After = json.RawMessage(before), json.RawMessage(after)
	e.OccurredAt = e.OccurredAt.UTC()
	return e, nil
}

// List returns the newest events for one subject, newest first.
func (l Log) List(ctx context.Context, q Querier, subjectType, subjectID string, limit int) ([]Event, error) {
	if limit < 1 || limit > 500 {
		limit = 100
	}
	rows, err := q.QueryContext(ctx, `SELECT `+columns+` FROM `+l.schema+`.audit_events
		WHERE subject_type=$1 AND subject_id=$2 ORDER BY seq DESC LIMIT $3`, subjectType, subjectID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	events := []Event{}
	for rows.Next() {
		e, err := scan(rows)
		if err != nil {
			return nil, err
		}
		events = append(events, e)
	}
	return events, rows.Err()
}

// Verify recomputes the chain visible to q and reports the first broken link. q
// should give one consistent view of the head and the events (a transaction);
// VerifyDB does that for a *sql.DB.
func (l Log) Verify(ctx context.Context, q Querier) (Report, error) {
	var headSeq int64
	var headHash string
	if err := q.QueryRowContext(ctx, `SELECT seq, hash FROM `+l.schema+`.audit_chain_head WHERE id=1`).Scan(&headSeq, &headHash); err != nil {
		return Report{}, fmt.Errorf("audit: read chain head: %w", err)
	}
	// Events appended after the head was read are not part of this verification.
	rows, err := q.QueryContext(ctx, `SELECT `+columns+` FROM `+l.schema+`.audit_events WHERE seq <= $1 ORDER BY seq`, headSeq)
	if err != nil {
		return Report{}, err
	}
	defer rows.Close()
	verifier := NewVerifier(l.key)
	for rows.Next() {
		e, err := scan(rows)
		if err != nil {
			return Report{}, err
		}
		if !verifier.Add(e) {
			return verifier.Finish(headSeq, headHash), nil
		}
	}
	if err := rows.Err(); err != nil {
		return Report{}, err
	}
	return verifier.Finish(headSeq, headHash), nil
}

// VerifyDB verifies the chain inside one REPEATABLE READ read-only transaction, so
// appends that commit during the scan cannot look like tampering.
func (l Log) VerifyDB(ctx context.Context, db *sql.DB) (Report, error) {
	tx, err := db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return Report{}, err
	}
	defer tx.Rollback()
	return l.Verify(ctx, tx)
}

// Cache limits how often the full chain is recomputed: within ttl a later call
// returns the previous report (with its original VerifiedAt) instead of scanning
// the table again. Concurrent callers share one scan. A nil Cache or a zero ttl
// disables caching.
type Cache struct {
	mu     sync.Mutex
	ttl    time.Duration
	at     time.Time
	report Report
}

func NewCache(ttl time.Duration) *Cache { return &Cache{ttl: ttl} }

func (c *Cache) Verify(ctx context.Context, run func(context.Context) (Report, error)) (Report, error) {
	if c == nil || c.ttl <= 0 {
		return run(ctx)
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.at.IsZero() && time.Since(c.at) < c.ttl {
		return c.report, nil
	}
	report, err := run(ctx)
	if err == nil {
		c.report, c.at = report, time.Now()
	}
	return report, err
}

// TraceID returns the W3C trace id of the active span, or "".
func TraceID(ctx context.Context) string {
	if sc := trace.SpanContextFromContext(ctx); sc.HasTraceID() {
		return sc.TraceID().String()
	}
	return ""
}
