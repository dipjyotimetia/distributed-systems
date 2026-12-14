package postgres

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"log/slog"
	"strconv"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"go.opentelemetry.io/otel/propagation"
)

const caseColumns = "id, transfer_id, reason, status, created_at, escalated_at, resolved_at, resolved_by, resolution, evidence - 'requestKey' - 'responseKey', evidence_closed_at, escalation_deadline IS NOT NULL, ai_draft, pending_resolution, pending_amount_minor, pending_by, pending_at, amount_minor, currency, reason_code"
const selectByTransfer = "SELECT " + caseColumns + " FROM disputes.cases WHERE customer_id=$1 AND transfer_id=$2"

type Store struct {
	db      *sql.DB
	audit   audit.Log
	auditOn bool
}

func scanCase(row interface{ Scan(...any) error }) (cases.Case, error) {
	var c cases.Case
	var evidence []byte
	var closed *time.Time
	var aiDraft []byte
	var pendingResolution *string
	var pendingAmount, pendingBy *int64
	var pendingAt *time.Time
	err := row.Scan(&c.ID, &c.TransferID, &c.Reason, &c.Status, &c.CreatedAt,
		&c.EscalatedAt, &c.ResolvedAt, &c.ResolvedBy, &c.Resolution, &evidence, &closed, &c.EvidenceEnabled, &aiDraft,
		&pendingResolution, &pendingAmount, &pendingBy, &pendingAt, &c.AmountMinor, &c.Currency, &c.ReasonCode)
	if err == nil && pendingBy != nil && pendingResolution != nil && pendingAt != nil {
		c.Pending = &cases.PendingResolution{Resolution: *pendingResolution, ProposedBy: *pendingBy, ProposedAt: *pendingAt, AmountMinor: pendingAmount}
	}
	if err == nil && len(evidence) != 0 {
		err = json.Unmarshal(evidence, &c.Evidence)
		if err == nil {
			c.Evidence.ClosedAt = closed
		}
	}
	if err == nil && len(aiDraft) != 0 {
		var draft any
		if unmarshalErr := json.Unmarshal(aiDraft, &draft); unmarshalErr == nil {
			c.AiDraft = draft
		} else {
			err = unmarshalErr
		}
	}
	c.InvestigationStage = c.Stage()
	return c, err
}

// Customer-facing reads never expose the operator-only approval state.
func (s *Store) ByTransfer(ctx context.Context, customer, transfer int64) (cases.Case, error) {
	c, err := scanCase(s.db.QueryRowContext(ctx, selectByTransfer, customer, transfer))
	return c.CustomerView(), err
}

func (s *Store) ByID(ctx context.Context, customer, id int64) (cases.Case, error) {
	c, err := scanCase(s.db.QueryRowContext(ctx, "SELECT "+caseColumns+" FROM disputes.cases WHERE customer_id=$1 AND id=$2", customer, id))
	return c.CustomerView(), err
}

// TraceParent returns the W3C traceparent of the span in ctx, or "" without one.
func TraceParent(ctx context.Context) string {
	carrier := propagation.MapCarrier{}
	propagation.TraceContext{}.Inject(ctx, carrier)
	return carrier.Get("traceparent")
}

// Create opens a dispute. amount is the authoritative transaction amount from the
// transactions service, or nil when it could not state one.
func (s *Store) Create(ctx context.Context, customer, transfer int64, reason string, delay time.Duration, amount *cases.Amount, reasonCode string) (cases.Case, bool, error) {
	var amountMinor *int64
	var currency *string
	if amount != nil && amount.MinorUnits > 0 && amount.Currency != "" {
		amountMinor, currency = &amount.MinorUnits, &amount.Currency
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cases.Case{}, false, err
	}
	defer tx.Rollback()
	c, err := scanCase(tx.QueryRowContext(ctx, `INSERT INTO disputes.cases (customer_id, transfer_id, reason, escalation_deadline, amount_minor, currency, reason_code)
		VALUES ($1,$2,$3,now()+$4*interval '1 microsecond',$5,$6,$7) ON CONFLICT (transfer_id) DO NOTHING RETURNING `+caseColumns,
		customer, transfer, reason, delay.Microseconds(), amountMinor, currency, reasonCode))
	if errors.Is(err, sql.ErrNoRows) {
		c, err = scanCase(tx.QueryRowContext(ctx, selectByTransfer, customer, transfer))
		return c, false, err
	}
	if err != nil {
		return c, false, err
	}
	_, err = tx.ExecContext(ctx, "INSERT INTO disputes.workflow_outbox (case_id, deadline, trace_parent) VALUES ($1,$2,NULLIF($3,''))",
		c.ID, c.CreatedAt.Add(delay), TraceParent(ctx))
	if err != nil {
		return c, false, err
	}
	return c, true, tx.Commit()
}

// Withdraw closes an OPEN dispute the customer no longer wants pursued.
// A repeat withdrawal returns the same case. An escalated, resolved, or
// pending-approval case conflicts, and another customer's case is not found.
// The status change and the investigation signal share one transaction.
func (s *Store) Withdraw(ctx context.Context, customer, id int64) (cases.Case, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cases.Case{}, err
	}
	defer tx.Rollback()
	var owner int64
	var status string
	var pending *string
	err = tx.QueryRowContext(ctx, `SELECT customer_id, status, pending_resolution FROM disputes.cases WHERE id=$1 FOR UPDATE`, id).
		Scan(&owner, &status, &pending)
	if err != nil {
		return cases.Case{}, err
	}
	if owner != customer {
		return cases.Case{}, sql.ErrNoRows
	}
	if status == "WITHDRAWN" {
		c, err := read(ctx, tx, id)
		if err != nil {
			return c, err
		}
		return c.CustomerView(), tx.Commit()
	}
	if status != "OPEN" || pending != nil {
		return cases.Case{}, cases.ErrConflict
	}
	c, err := scanCase(tx.QueryRowContext(ctx, `WITH updated AS (
  UPDATE disputes.cases SET status='WITHDRAWN', resolved_at=clock_timestamp(),
    resolution='Withdrawn by the customer', revision=revision+1,
    evidence_closed_at=CASE WHEN evidence IS NOT NULL THEN coalesce(evidence_closed_at, clock_timestamp()) ELSE evidence_closed_at END
  WHERE id=$1 AND customer_id=$2 AND status='OPEN' AND pending_resolution IS NULL RETURNING *
 ), queued AS (
  INSERT INTO disputes.signal_outbox SELECT id, revision FROM updated WHERE escalation_deadline IS NOT NULL
  ON CONFLICT(case_id) DO UPDATE SET revision=excluded.revision
 ) SELECT `+caseColumns+` FROM updated`, id, customer))
	if err != nil {
		return cases.Case{}, err
	}
	return c.CustomerView(), tx.Commit()
}

func (s *Store) CustomerCases(ctx context.Context, customer int64) ([]cases.Case, error) {
	items, err := s.list(ctx, "WHERE customer_id=$1 ORDER BY id DESC", customer)
	for i := range items {
		items[i] = items[i].CustomerView()
	}
	return items, err
}

func (s *Store) OperationsQueue(ctx context.Context, limit, offset int64) ([]cases.Case, error) {
	return s.list(ctx, `WHERE status IN ('OPEN','ESCALATED')
   ORDER BY status, id LIMIT $1 OFFSET $2`, limit, offset)
}

func (s *Store) list(ctx context.Context, query string, args ...any) ([]cases.Case, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT "+caseColumns+" FROM disputes.cases "+query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []cases.Case{}
	for rows.Next() {
		c, err := scanCase(rows)
		if err != nil {
			return nil, err
		}
		items = append(items, c)
	}
	return items, rows.Err()
}

const resolveSQL = `WITH updated AS (
  UPDATE disputes.cases SET status='RESOLVED', resolved_at=now(), resolved_by=$2,
    resolution=$3, revision=revision+1,
    pending_resolution=NULL, pending_amount_minor=NULL, pending_by=NULL, pending_at=NULL,
    evidence_closed_at=CASE WHEN evidence IS NOT NULL THEN coalesce(evidence_closed_at,clock_timestamp()) END
  WHERE id=$1 AND status IN ('OPEN','ESCALATED') RETURNING *
 ), queued AS (
  INSERT INTO disputes.signal_outbox SELECT id, revision FROM updated WHERE escalation_deadline IS NOT NULL
  ON CONFLICT(case_id) DO UPDATE SET revision=excluded.revision
 ) SELECT ` + caseColumns + ` FROM updated`

type caseState struct {
	status      string
	resolution  *string
	pendingBy   *int64
	pendingText *string
	pendingAmt  *int64
	amountMinor *int64
	currency    *string
}

// lock reads the case state under a row lock, which serialises concurrent
// proposals, approvals and rejections of one dispute.
func lock(ctx context.Context, tx *sql.Tx, id int64) (caseState, error) {
	var st caseState
	err := tx.QueryRowContext(ctx, `SELECT status, resolution, pending_by, pending_resolution, pending_amount_minor, amount_minor, currency FROM disputes.cases WHERE id=$1 FOR UPDATE`, id).
		Scan(&st.status, &st.resolution, &st.pendingBy, &st.pendingText, &st.pendingAmt, &st.amountMinor, &st.currency)
	return st, err
}

func read(ctx context.Context, tx *sql.Tx, id int64) (cases.Case, error) {
	return scanCase(tx.QueryRowContext(ctx, "SELECT "+caseColumns+" FROM disputes.cases WHERE id=$1", id))
}

// Resolve resolves a dispute, or, when requireApproval is set, records the
// resolution as a proposal that a different operator must approve with
// ApproveResolution. The workflow signal is queued only when the dispute is
// actually resolved. The state change and its audit event share one transaction.
// Retrying the same resolution is idempotent; a different one conflicts.
func (s *Store) Resolve(ctx context.Context, id int64, actor audit.Actor, summary string, requireApproval bool, amountMinor *int64) (cases.Case, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cases.Case{}, err
	}
	defer tx.Rollback()
	st, err := lock(ctx, tx, id)
	if err != nil {
		return cases.Case{}, err
	}
	switch {
	case st.status == "WITHDRAWN":
		// The customer closed the case; an operator cannot resolve or propose a
		// resolution for it (a proposal could never be approved).
		return cases.Case{}, cases.ErrConflict
	case st.status == "RESOLVED":
		if st.resolution != nil && *st.resolution == summary {
			return read(ctx, tx, id)
		}
		return cases.Case{}, cases.ErrConflict
	case st.pendingBy != nil:
		if *st.pendingBy == actor.ID && st.pendingText != nil && *st.pendingText == summary {
			return read(ctx, tx, id)
		}
		return cases.Case{}, cases.ErrConflict
	case requireApproval:
		if _, err = tx.ExecContext(ctx, `UPDATE disputes.cases SET pending_resolution=$2, pending_amount_minor=$3, pending_by=$4, pending_at=now() WHERE id=$1`,
			id, summary, amountMinor, actor.ID); err != nil {
			return cases.Case{}, err
		}
		if err = s.appendAudit(ctx, tx, actor, "dispute.resolution.proposed", id,
			map[string]any{"status": st.status},
			map[string]any{"status": st.status, "pendingResolution": summary, "amountMinor": amountMinor, "proposedBy": actor.ID,
				"transactionAmountMinor": st.amountMinor, "currency": st.currency}); err != nil {
			return cases.Case{}, err
		}
	default:
		if _, err = s.apply(ctx, tx, id, actor.ID, summary); err != nil {
			return cases.Case{}, err
		}
		if err = s.appendAudit(ctx, tx, actor, "dispute.resolved", id,
			map[string]any{"status": st.status},
			map[string]any{"status": "RESOLVED", "resolution": summary, "resolvedBy": actor.ID, "amountMinor": amountMinor,
				"transactionAmountMinor": st.amountMinor, "currency": st.currency}); err != nil {
			return cases.Case{}, err
		}
	}
	c, err := read(ctx, tx, id)
	if err != nil {
		return c, err
	}
	return c, tx.Commit()
}

// apply writes the resolution and queues the workflow signal.
func (s *Store) apply(ctx context.Context, tx *sql.Tx, id, resolvedBy int64, summary string) (cases.Case, error) {
	c, err := scanCase(tx.QueryRowContext(ctx, resolveSQL, id, resolvedBy, summary))
	if errors.Is(err, sql.ErrNoRows) {
		return c, cases.ErrConflict
	}
	return c, err
}

// ApproveResolution applies the pending resolution as a different operator. The
// proposing operator gets approval.ErrSameOperator (and the refusal is audited).
func (s *Store) ApproveResolution(ctx context.Context, id int64, actor audit.Actor) (cases.Case, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cases.Case{}, err
	}
	defer tx.Rollback()
	st, err := lock(ctx, tx, id)
	if err != nil {
		return cases.Case{}, err
	}
	if st.pendingBy == nil || st.pendingText == nil || st.status == "RESOLVED" || st.status == "WITHDRAWN" {
		return cases.Case{}, cases.ErrConflict
	}
	if err = approval.CheckApprover(*st.pendingBy, actor.ID); err != nil {
		_ = tx.Rollback()
		s.recordRefusal(ctx, actor, id, *st.pendingBy)
		return cases.Case{}, err
	}
	summary := *st.pendingText
	c, err := s.apply(ctx, tx, id, *st.pendingBy, summary)
	if err != nil {
		return c, err
	}
	if err = s.appendAudit(ctx, tx, actor, "dispute.resolution.approved", id,
		map[string]any{"status": st.status, "pendingResolution": summary, "proposedBy": *st.pendingBy, "amountMinor": st.pendingAmt},
		map[string]any{"status": "RESOLVED", "resolution": summary, "resolvedBy": *st.pendingBy, "approvedBy": actor.ID, "amountMinor": st.pendingAmt,
			"transactionAmountMinor": st.amountMinor, "currency": st.currency}); err != nil {
		return cases.Case{}, err
	}
	return c, tx.Commit()
}

// RejectResolution discards the pending resolution. A different operator rejects
// it; the proposer may withdraw their own. The dispute stays open and no workflow
// signal is queued.
func (s *Store) RejectResolution(ctx context.Context, id int64, actor audit.Actor) (cases.Case, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return cases.Case{}, err
	}
	defer tx.Rollback()
	st, err := lock(ctx, tx, id)
	if err != nil {
		return cases.Case{}, err
	}
	if st.pendingBy == nil || st.pendingText == nil || st.status == "RESOLVED" || st.status == "WITHDRAWN" {
		return cases.Case{}, cases.ErrConflict
	}
	action := "dispute.resolution.rejected"
	if *st.pendingBy == actor.ID {
		action = "dispute.resolution.withdrawn"
	}
	if _, err = tx.ExecContext(ctx, `UPDATE disputes.cases SET pending_resolution=NULL, pending_amount_minor=NULL, pending_by=NULL, pending_at=NULL WHERE id=$1`, id); err != nil {
		return cases.Case{}, err
	}
	if err = s.appendAudit(ctx, tx, actor, action, id,
		map[string]any{"status": st.status, "pendingResolution": *st.pendingText, "proposedBy": *st.pendingBy},
		map[string]any{"status": st.status}); err != nil {
		return cases.Case{}, err
	}
	c, err := read(ctx, tx, id)
	if err != nil {
		return c, err
	}
	return c, tx.Commit()
}

// ErrAuditDisabled is returned by audited operations on a store opened without an
// audit key (the worker process, which performs no operator actions).
var ErrAuditDisabled = errors.New("audit log is not configured: AUDIT_HMAC_KEY is required")

func (s *Store) appendAudit(ctx context.Context, tx *sql.Tx, actor audit.Actor, action string, id int64, before, after any) error {
	if !s.auditOn {
		return ErrAuditDisabled
	}
	_, err := s.audit.Append(ctx, tx, audit.Entry{Actor: actor, Action: action, SubjectType: "dispute", SubjectID: strconv.FormatInt(id, 10), Before: before, After: after})
	return err
}

// recordRefusal audits a refused self-approval. The refusal must not fail because
// the audit write failed, so a write error is only logged.
func (s *Store) recordRefusal(ctx context.Context, actor audit.Actor, id, proposer int64) {
	if !s.auditOn {
		return
	}
	err := s.audit.Record(ctx, s.db, audit.Entry{Actor: actor, Action: "dispute.resolution.self_approval_refused", SubjectType: "dispute",
		SubjectID: strconv.FormatInt(id, 10), Before: map[string]any{"proposedBy": proposer}})
	if err != nil {
		slog.Error("Could not audit refused self-approval", "dispute", id, "error", err)
	}
}

// Audit returns the newest audit events for a subject (for example "dispute", "12").
func (s *Store) Audit(ctx context.Context, subjectType, subjectID string, limit int) ([]audit.Event, error) {
	if !s.auditOn {
		return nil, ErrAuditDisabled
	}
	return s.audit.List(ctx, s.db, subjectType, subjectID, limit)
}

// VerifyAudit recomputes the audit hash chain in one consistent snapshot.
func (s *Store) VerifyAudit(ctx context.Context) (audit.Report, error) {
	if !s.auditOn {
		return audit.Report{}, ErrAuditDisabled
	}
	return s.audit.VerifyDB(ctx, s.db)
}

func (s *Store) Escalate(ctx context.Context, id int64) error {
	_, err := s.db.ExecContext(ctx, "UPDATE disputes.cases SET status='ESCALATED', escalated_at=now() WHERE id=$1 AND status='OPEN'", id)
	return err
}

// SaveAiDraft stores an operator-facing AI research draft and signals the investigation workflow.
func (s *Store) SaveAiDraft(ctx context.Context, id int64, draft json.RawMessage) (cases.Case, error) {
	c, err := scanCase(s.db.QueryRowContext(ctx, `WITH updated AS (
  UPDATE disputes.cases SET ai_draft=$2::jsonb, revision=revision+1
  WHERE id=$1 AND status IN ('OPEN','ESCALATED') RETURNING *
 ), queued AS (
  INSERT INTO disputes.signal_outbox SELECT id, revision FROM updated WHERE escalation_deadline IS NOT NULL
  ON CONFLICT(case_id) DO UPDATE SET revision=excluded.revision
 ) SELECT `+caseColumns+` FROM updated`, id, draft))
	if !errors.Is(err, sql.ErrNoRows) {
		return c, err
	}
	c, err = scanCase(s.db.QueryRowContext(ctx, "SELECT "+caseColumns+" FROM disputes.cases WHERE id=$1", id))
	if err != nil {
		return c, err
	}
	return c, cases.ErrConflict
}

// ByIDInternal loads a case without customer scoping (internal AI worker).
func (s *Store) ByIDInternal(ctx context.Context, id int64) (cases.Case, error) {
	c, err := scanCase(s.db.QueryRowContext(ctx, "SELECT "+caseColumns+" FROM disputes.cases WHERE id=$1", id))
	return c.CustomerView(), err
}

// NeedsAiDraft reports whether research should be started for the case.
func (s *Store) NeedsAiDraft(ctx context.Context, id int64) (bool, error) {
	var needed bool
	err := s.db.QueryRowContext(ctx, `SELECT status IN ('OPEN','ESCALATED') AND ai_draft IS NULL
		AND (status='ESCALATED' OR evidence_closed_at IS NOT NULL OR
			(evidence IS NULL AND escalation_deadline IS NOT NULL AND status='OPEN'))
		FROM disputes.cases WHERE id=$1`, id).Scan(&needed)
	return needed, err
}

// New returns the store. auditKey is the audit hash-chain HMAC key
// (AUDIT_HMAC_KEY). An empty key opens the store without audit support, which is
// only for processes that perform no operator actions (the worker); audited
// operations then fail with ErrAuditDisabled. A key that is set must be valid.
func New(db *sql.DB, auditKey []byte) (*Store, error) {
	if len(auditKey) == 0 {
		return &Store{db: db}, nil
	}
	log, err := audit.New("disputes", auditKey)
	if err != nil {
		return nil, err
	}
	return &Store{db: db, audit: log, auditOn: true}, nil
}
