package store

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/approval"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/screen"
	"github.com/google/uuid"
	_ "github.com/jackc/pgx/v5/stdlib"
	"go.opentelemetry.io/otel/propagation"
)

type Case struct {
	ID, FullName, DocumentReference, Status string
	CustomerID                              int64
	SubmittedAt                             time.Time
	// Pending four-eyes proposal, filled by Queue and RecordDecision only (operator
	// reads). ProposedBy is 0 and ProposedAt is the zero time when none is pending.
	PendingApproval bool
	ProposedBy      int64
	ProposedAt      time.Time
}

// operatorColumns reads a case together with its pending proposal. The join is on
// the pending_approvals primary key, so the queue stays one indexed query.
const operatorColumns = `SELECT c.id, c.customer_id, c.full_name, c.document_reference, c.status, c.created_at, p.proposed_by, p.proposed_at
	FROM kyc.cases c LEFT JOIN kyc.pending_approvals p ON p.case_id = c.id`

func scanOperatorCase(row interface{ Scan(...any) error }) (Case, error) {
	var item Case
	var by sql.NullInt64
	var at sql.NullTime
	if err := row.Scan(&item.ID, &item.CustomerID, &item.FullName, &item.DocumentReference, &item.Status, &item.SubmittedAt, &by, &at); err != nil {
		return Case{}, err
	}
	// Only a case in PENDING_APPROVAL has a live proposal; an orphan row is ignored.
	if by.Valid && item.Status == StatusPendingApproval {
		item.PendingApproval, item.ProposedBy, item.ProposedAt = true, by.Int64, at.Time.UTC()
	}
	return item, nil
}

// StatusPendingApproval marks a high-risk approval that still needs a second operator.
const StatusPendingApproval = "PENDING_APPROVAL"

// Store persists KYC cases. FourEyes decides which approvals need a second operator;
// the zero value disables four-eyes approval.
type Store struct {
	db       *sql.DB
	audit    audit.Log
	FourEyes approval.Rule
}

// Open connects to the database. auditKey is the HMAC key of the audit log
// (AUDIT_HMAC_KEY); it is required because every operator decision is audited.
func Open(url string, auditKey []byte) (*Store, error) {
	log, err := audit.New("kyc", auditKey)
	if err != nil {
		return nil, err
	}
	db, err := sql.Open("pgx", url)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(8)
	return &Store{db: db, audit: log}, nil
}

func (s *Store) Close() error { return s.db.Close() }

// Ping checks database connectivity (used by the health endpoint).
func (s *Store) Ping(ctx context.Context) error { return s.db.PingContext(ctx) }

// migrationLock serialises concurrent Migrate calls (API and worker start together,
// and tests run packages in parallel): CREATE ... IF NOT EXISTS is not safe to race.
const migrationLock = 7316001

func (s *Store) Migrate(ctx context.Context) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `SELECT pg_advisory_xact_lock($1)`, migrationLock); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `
		-- The schema is normally pre-created and owned by the service role (see
		-- kubernetes/base/database/kyc-bootstrap.sql). Only create it when missing, because
		-- CREATE SCHEMA checks database-level CREATE even with IF NOT EXISTS.
		DO $$ BEGIN
			IF to_regnamespace('kyc') IS NULL THEN CREATE SCHEMA kyc; END IF;
		END $$;
		CREATE TABLE IF NOT EXISTS kyc.cases (
			id UUID PRIMARY KEY,
			customer_id BIGINT NOT NULL,
			full_name TEXT NOT NULL,
			document_reference TEXT NOT NULL,
			status TEXT NOT NULL,
			created_at TIMESTAMPTZ NOT NULL DEFAULT now()
		);
		CREATE TABLE IF NOT EXISTS kyc.outbox (
			case_id UUID PRIMARY KEY REFERENCES kyc.cases(id),
			started_at TIMESTAMPTZ
		);
		ALTER TABLE kyc.outbox ADD COLUMN IF NOT EXISTS claimed_at TIMESTAMPTZ;
		-- W3C traceparent of the request that queued the row, so the workflow start joins its trace.
		ALTER TABLE kyc.outbox ADD COLUMN IF NOT EXISTS trace_parent TEXT;
		CREATE TABLE IF NOT EXISTS kyc.decisions (
			case_id UUID PRIMARY KEY REFERENCES kyc.cases(id),
			approve BOOLEAN NOT NULL
		);
		-- First operator's proposal for a high-risk approval; removed when the second
		-- operator approves or rejects it. The history is kept in kyc.audit_events.
		CREATE TABLE IF NOT EXISTS kyc.pending_approvals (
			case_id UUID PRIMARY KEY REFERENCES kyc.cases(id),
			proposed_by BIGINT NOT NULL,
			proposed_at TIMESTAMPTZ NOT NULL DEFAULT now()
		);`+audit.DDL("kyc")); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) Apply(ctx context.Context, customer int64, name, reference string) (Case, error) {
	latest, err := s.latest(ctx, customer)
	if err != nil {
		return Case{}, err
	}
	if latest.Status == "PENDING" || latest.Status == StatusPendingApproval || latest.Status == "APPROVED" {
		return latest, nil
	}
	item := Case{ID: uuid.NewString(), CustomerID: customer, FullName: name, DocumentReference: reference, Status: "PENDING"}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Case{}, err
	}
	defer tx.Rollback()
	if err = tx.QueryRowContext(ctx, `INSERT INTO kyc.cases (id, customer_id, full_name, document_reference, status) VALUES ($1,$2,$3,$4,'PENDING') RETURNING created_at`,
		item.ID, customer, name, reference).Scan(&item.SubmittedAt); err != nil {
		return Case{}, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO kyc.outbox (case_id, trace_parent) VALUES ($1, NULLIF($2, ''))`, item.ID, TraceParent(ctx)); err != nil {
		return Case{}, err
	}
	return item, tx.Commit()
}

func (s *Store) Latest(ctx context.Context, customer int64) (Case, error) {
	item, err := s.latest(ctx, customer)
	if errors.Is(err, sql.ErrNoRows) {
		return Case{Status: "NONE"}, nil
	}
	return item, err
}

func (s *Store) latest(ctx context.Context, customer int64) (Case, error) {
	var item Case
	err := s.db.QueryRowContext(ctx, `SELECT id, customer_id, full_name, document_reference, status, created_at FROM kyc.cases
		WHERE customer_id=$1 ORDER BY created_at DESC LIMIT 1`, customer).
		Scan(&item.ID, &item.CustomerID, &item.FullName, &item.DocumentReference, &item.Status, &item.SubmittedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Case{Status: "NONE"}, nil
	}
	return item, err
}

// Queue lists cases waiting for an operator: pending cases that screen.Assess
// sends to review (any reference that is neither a structured document id nor
// REJECT), high-risk references (which are always routed to review) and
// proposals awaiting approval. The review rule is screen.Assess's, expressed in
// SQL with the same pattern and reject word.
func (s *Store) Queue(ctx context.Context) ([]Case, error) {
	rows, err := s.db.QueryContext(ctx, operatorColumns+`
		WHERE (c.status='PENDING' AND (
				(upper(btrim(c.document_reference)) !~ $2 AND upper(btrim(c.document_reference)) <> $3)
				OR upper(btrim(c.document_reference))=ANY($1)))
			OR c.status='PENDING_APPROVAL'
		ORDER BY c.created_at LIMIT 50`, pq(s.FourEyes.References()), screen.DocumentIDPattern, screen.RejectReference)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var items []Case
	for rows.Next() {
		item, err := scanOperatorCase(rows)
		if err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, rows.Err()
}

func (s *Store) Reference(ctx context.Context, id string) (string, error) {
	var reference string
	err := s.db.QueryRowContext(ctx, `SELECT document_reference FROM kyc.cases WHERE id=$1`, id).Scan(&reference)
	return reference, err
}

// DecisionResult is the outcome of an operator decision. Final is true when the
// decision is binding and the review workflow may be signalled; it is false while a
// high-risk approval waits for a second operator or after a proposal was rejected.
type DecisionResult struct {
	Case  Case
	Final bool
}

// Kind is what an operator meant to do. KindLegacy is the old approve/reject
// flag alone; every other kind is checked against the locked case state.
type Kind int

const (
	KindLegacy Kind = iota
	KindApprove
	KindReject
	KindWithdraw
	KindApproveProposal
	KindRejectProposal
)

// Intent is an operator's decision request. ExpectedProposer (0 = unchecked) is
// the proposer the operator saw.
type Intent struct {
	Kind             Kind
	Approve          bool // only used by KindLegacy
	ExpectedProposer int64
}

// ErrStale means the case is not in the state the intent needs (it changed since
// the operator loaded it). Nothing is written.
var ErrStale = errors.New("case changed since it was loaded")

func (i Intent) approves() bool {
	switch i.Kind {
	case KindApprove, KindApproveProposal:
		return true
	case KindReject, KindWithdraw, KindRejectProposal:
		return false
	}
	return i.Approve
}

// RecordDecision applies an operator decision and its audit event in one
// transaction.
//
//   - PENDING, approve, high-risk reference: the case becomes PENDING_APPROVAL and the
//     decision is only a proposal (Final=false).
//   - PENDING otherwise: the decision is final.
//   - PENDING_APPROVAL: a different operator approves (final APPROVED) or rejects the
//     proposal (back to PENDING, Final=false). The proposing operator gets
//     approval.ErrSameOperator.
//
// sql.ErrNoRows means the case is not waiting for a decision.
func (s *Store) RecordDecision(ctx context.Context, id string, approve bool, actor audit.Actor) (DecisionResult, error) {
	return s.RecordIntent(ctx, id, Intent{Approve: approve}, actor)
}

// RecordIntent is RecordDecision with an explicit intent. Beyond the rules above:
// KindApprove/KindReject need PENDING; KindWithdraw needs PENDING_APPROVAL with the
// caller as proposer; KindApproveProposal/KindRejectProposal need PENDING_APPROVAL
// (and ExpectedProposer, when set). Anything else returns ErrStale.
func (s *Store) RecordIntent(ctx context.Context, id string, intent Intent, actor audit.Actor) (DecisionResult, error) {
	approve := intent.approves()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return DecisionResult{}, err
	}
	defer tx.Rollback()
	var current, reference string
	if err = tx.QueryRowContext(ctx, `SELECT status, document_reference FROM kyc.cases WHERE id=$1 FOR UPDATE`, id).Scan(&current, &reference); err != nil {
		return DecisionResult{}, err
	}
	var result DecisionResult
	switch current {
	case "PENDING":
		if intent.Kind != KindLegacy && intent.Kind != KindApprove && intent.Kind != KindReject {
			return DecisionResult{}, ErrStale
		}
		if s.FourEyes.ApprovalNeedsSecondOperator(reference, approve) {
			result, err = s.propose(ctx, tx, id, actor)
		} else {
			result, err = s.finalize(ctx, tx, id, approve, actor, "kyc.decision.recorded", map[string]any{"status": current})
		}
	case StatusPendingApproval:
		if intent.Kind == KindApprove || intent.Kind == KindReject {
			return DecisionResult{}, ErrStale
		}
		var proposer int64
		if err = tx.QueryRowContext(ctx, `SELECT proposed_by FROM kyc.pending_approvals WHERE case_id=$1`, id).Scan(&proposer); err != nil {
			return DecisionResult{}, err
		}
		if (intent.Kind == KindWithdraw && proposer != actor.ID) ||
			(intent.Kind != KindLegacy && intent.ExpectedProposer != 0 && intent.ExpectedProposer != proposer) {
			return DecisionResult{}, ErrStale
		}
		before := map[string]any{"status": current, "proposedBy": proposer}
		if proposer == actor.ID && !approve {
			// The proposer may withdraw their own proposal.
			result, err = s.reopen(ctx, tx, id, actor, before, "kyc.decision.proposal_withdrawn")
			break
		}
		if err = approval.CheckApprover(proposer, actor.ID); err != nil {
			_ = tx.Rollback()
			s.recordRefusal(ctx, id, actor, proposer)
			return DecisionResult{}, err
		}
		if approve {
			result, err = s.finalize(ctx, tx, id, true, actor, "kyc.decision.approved", before)
		} else {
			result, err = s.reopen(ctx, tx, id, actor, before, "kyc.decision.proposal_rejected")
		}
	default:
		return DecisionResult{}, sql.ErrNoRows
	}
	if err != nil {
		return DecisionResult{}, err
	}
	return result, tx.Commit()
}

func (s *Store) propose(ctx context.Context, tx *sql.Tx, id string, actor audit.Actor) (DecisionResult, error) {
	if _, err := tx.ExecContext(ctx, `UPDATE kyc.cases SET status=$2 WHERE id=$1`, id, StatusPendingApproval); err != nil {
		return DecisionResult{}, err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO kyc.pending_approvals (case_id, proposed_by) VALUES ($1,$2)`, id, actor.ID); err != nil {
		return DecisionResult{}, err
	}
	return s.audited(ctx, tx, id, false, audit.Entry{Actor: actor, Action: "kyc.decision.proposed", SubjectType: "kyc_case", SubjectID: id,
		Before: map[string]any{"status": "PENDING"}, After: map[string]any{"status": StatusPendingApproval, "proposedBy": actor.ID, "approve": true}})
}

func (s *Store) finalize(ctx context.Context, tx *sql.Tx, id string, approve bool, actor audit.Actor, action string, before map[string]any) (DecisionResult, error) {
	status := "REJECTED"
	if approve {
		status = "APPROVED"
	}
	if _, err := tx.ExecContext(ctx, `UPDATE kyc.cases SET status=$2 WHERE id=$1`, id, status); err != nil {
		return DecisionResult{}, err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO kyc.decisions (case_id, approve) VALUES ($1,$2) ON CONFLICT (case_id) DO NOTHING`, id, approve); err != nil {
		return DecisionResult{}, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM kyc.pending_approvals WHERE case_id=$1`, id); err != nil {
		return DecisionResult{}, err
	}
	after := map[string]any{"status": status, "decidedBy": actor.ID}
	return s.audited(ctx, tx, id, true, audit.Entry{Actor: actor, Action: action, SubjectType: "kyc_case", SubjectID: id, Before: before, After: after})
}

func (s *Store) reopen(ctx context.Context, tx *sql.Tx, id string, actor audit.Actor, before map[string]any, action string) (DecisionResult, error) {
	if _, err := tx.ExecContext(ctx, `UPDATE kyc.cases SET status='PENDING' WHERE id=$1`, id); err != nil {
		return DecisionResult{}, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM kyc.pending_approvals WHERE case_id=$1`, id); err != nil {
		return DecisionResult{}, err
	}
	return s.audited(ctx, tx, id, false, audit.Entry{Actor: actor, Action: action, SubjectType: "kyc_case", SubjectID: id,
		Before: before, After: map[string]any{"status": "PENDING", "by": actor.ID}})
}

// audited appends the audit event and reads the case back in the same transaction.
func (s *Store) audited(ctx context.Context, tx *sql.Tx, id string, final bool, entry audit.Entry) (DecisionResult, error) {
	if _, err := s.audit.Append(ctx, tx, entry); err != nil {
		return DecisionResult{}, err
	}
	item, err := scanOperatorCase(tx.QueryRowContext(ctx, operatorColumns+` WHERE c.id=$1`, id))
	if err != nil {
		return DecisionResult{}, err
	}
	return DecisionResult{Case: item, Final: final}, nil
}

// recordRefusal logs a refused self-approval. The refusal itself must not fail
// because the audit write failed, so a write error is only logged.
func (s *Store) recordRefusal(ctx context.Context, id string, actor audit.Actor, proposer int64) {
	err := s.audit.Record(ctx, s.db, audit.Entry{Actor: actor, Action: "kyc.decision.self_approval_refused", SubjectType: "kyc_case", SubjectID: id,
		Before: map[string]any{"status": StatusPendingApproval, "proposedBy": proposer}})
	if err != nil {
		log.Printf("kyc audit: could not record refused self-approval for case %s: %v", id, err)
	}
}

// Audit returns the newest audit events for a case.
func (s *Store) Audit(ctx context.Context, subjectType, subjectID string, limit int) ([]audit.Event, error) {
	return s.audit.List(ctx, s.db, subjectType, subjectID, limit)
}

// VerifyAudit recomputes the audit hash chain in one consistent snapshot.
func (s *Store) VerifyAudit(ctx context.Context) (audit.Report, error) {
	return s.audit.VerifyDB(ctx, s.db)
}

func (s *Store) Decision(ctx context.Context, id string) (*bool, error) {
	var approve bool
	err := s.db.QueryRowContext(ctx, `SELECT approve FROM kyc.decisions WHERE case_id=$1`, id).Scan(&approve)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &approve, nil
}

// ErrApprovalRequired is returned when automation tries to approve a high-risk
// case that has no stored operator decision.
var ErrApprovalRequired = errors.New("a high-risk case can only be approved by operators")

// Complete applies the automated screening outcome to a case that is still
// PENDING and audits the transition with the system actor. A high-risk case is
// never approved this way: it needs the stored (four-eyes) operator decision.
func (s *Store) Complete(ctx context.Context, id, status string) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var current, reference string
	if err = tx.QueryRowContext(ctx, `SELECT status, document_reference FROM kyc.cases WHERE id=$1 FOR UPDATE`, id).Scan(&current, &reference); err != nil {
		return err
	}
	if current != "PENDING" {
		return nil
	}
	if status == "APPROVED" && s.FourEyes.HighRisk(reference) {
		var approved bool
		err = tx.QueryRowContext(ctx, `SELECT approve FROM kyc.decisions WHERE case_id=$1`, id).Scan(&approved)
		if errors.Is(err, sql.ErrNoRows) || (err == nil && !approved) {
			return ErrApprovalRequired
		}
		if err != nil {
			return err
		}
	}
	if _, err = tx.ExecContext(ctx, `UPDATE kyc.cases SET status=$2 WHERE id=$1`, id, status); err != nil {
		return err
	}
	if _, err = s.audit.Append(ctx, tx, audit.Entry{Actor: audit.System(), Action: "kyc.screening.completed", SubjectType: "kyc_case", SubjectID: id,
		Before: map[string]any{"status": current}, After: map[string]any{"status": status}}); err != nil {
		return err
	}
	return tx.Commit()
}

// ClaimLease is how long a claimed outbox row stays reserved for one worker.
// A worker that crashes between Claim and MarkStarted leaves the row to be
// reclaimed after the lease expires.
const ClaimLease = time.Minute

// Claimed is one leased outbox row.
type Claimed struct {
	ID string
	// TraceParent is the W3C traceparent captured when the row was queued ("" if none).
	TraceParent string
}

// TraceParent returns the W3C traceparent of the span in ctx, or "" without one.
func TraceParent(ctx context.Context) string {
	carrier := propagation.MapCarrier{}
	propagation.TraceContext{}.Inject(ctx, carrier)
	return carrier.Get("traceparent")
}

// Claim leases up to 20 outbox rows whose review workflow has not been started.
// started_at is only set by MarkStarted once Temporal accepted the start.
func (s *Store) Claim(ctx context.Context) ([]Claimed, error) {
	rows, err := s.db.QueryContext(ctx, `UPDATE kyc.outbox SET claimed_at=now()
		WHERE case_id IN (
			SELECT case_id FROM kyc.outbox
			WHERE started_at IS NULL AND (claimed_at IS NULL OR claimed_at < now() - make_interval(secs => $1))
			ORDER BY case_id LIMIT 20
			FOR UPDATE SKIP LOCKED)
		RETURNING case_id, coalesce(trace_parent, '')`, ClaimLease.Seconds())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var claimed []Claimed
	for rows.Next() {
		var item Claimed
		if err := rows.Scan(&item.ID, &item.TraceParent); err != nil {
			return nil, err
		}
		claimed = append(claimed, item)
	}
	return claimed, rows.Err()
}

// MarkStarted records that the review workflow for a case exists.
func (s *Store) MarkStarted(ctx context.Context, id string) error {
	_, err := s.db.ExecContext(ctx, `UPDATE kyc.outbox SET started_at=now() WHERE case_id=$1`, id)
	return err
}

// Release returns a claimed row to the queue after a failed start.
func (s *Store) Release(ctx context.Context, id string) error {
	_, err := s.db.ExecContext(ctx, `UPDATE kyc.outbox SET claimed_at=NULL WHERE case_id=$1 AND started_at IS NULL`, id)
	return err
}

// pq adapts a string slice for a Postgres text[] parameter.
func pq(values []string) any {
	if values == nil {
		values = []string{}
	}
	return values
}
