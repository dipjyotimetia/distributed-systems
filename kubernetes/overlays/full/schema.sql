CREATE TABLE IF NOT EXISTS disputes.cases (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id bigint NOT NULL UNIQUE,
    customer_id bigint NOT NULL,
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'ESCALATED', 'RESOLVED', 'WITHDRAWN')),
    created_at timestamptz NOT NULL DEFAULT now(),
    escalated_at timestamptz,
    resolved_at timestamptz,
    resolved_by bigint,
    resolution text
);

CREATE INDEX IF NOT EXISTS disputes_customer_idx ON disputes.cases (customer_id, id DESC);
CREATE INDEX IF NOT EXISTS disputes_queue_idx ON disputes.cases (status, id)
    WHERE status IN ('OPEN', 'ESCALATED');

-- A fresh CREATE names its inline check cases_status_check. An existing database
-- keeps that check, which would still reject WITHDRAWN, so drop every status
-- check and install one named constraint. Safe to run again.
DO $$
DECLARE name text;
BEGIN
  FOR name IN
    SELECT con.conname
    FROM pg_constraint con
    JOIN pg_class rel ON rel.oid = con.conrelid
    JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
    WHERE nsp.nspname = 'disputes' AND rel.relname = 'cases' AND con.contype = 'c'
      AND pg_get_constraintdef(con.oid) LIKE '%RESOLVED%'
  LOOP
    EXECUTE format('ALTER TABLE disputes.cases DROP CONSTRAINT %I', name);
  END LOOP;
END $$;
ALTER TABLE disputes.cases ADD CONSTRAINT cases_status
    CHECK (status IN ('OPEN', 'ESCALATED', 'RESOLVED', 'WITHDRAWN'));

CREATE TABLE IF NOT EXISTS disputes.workflow_outbox (
    case_id bigint PRIMARY KEY REFERENCES disputes.cases (id),
    deadline timestamptz NOT NULL
);

-- W3C traceparent of the request that opened the case, so the dispatcher starts the
-- workflow inside the same distributed trace. NULL for rows queued without one.
ALTER TABLE disputes.workflow_outbox ADD COLUMN IF NOT EXISTS trace_parent text;

-- A null escalation deadline identifies cases started by the legacy workflow.
ALTER TABLE disputes.cases
    ADD COLUMN IF NOT EXISTS escalation_deadline timestamptz,
    ADD COLUMN IF NOT EXISTS revision bigint NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS evidence jsonb,
    ADD COLUMN IF NOT EXISTS evidence_deadline timestamptz,
    ADD COLUMN IF NOT EXISTS evidence_closed_at timestamptz,
    ADD COLUMN IF NOT EXISTS ai_draft jsonb;

CREATE TABLE IF NOT EXISTS disputes.signal_outbox (
    case_id bigint PRIMARY KEY REFERENCES disputes.cases (id) ON DELETE CASCADE,
    revision bigint NOT NULL
);

-- Four-eyes: a resolution above the configured amount threshold is first proposed by
-- one operator and only applied when a different operator approves it. The case stays
-- OPEN/ESCALATED and no workflow signal is queued until the approval.
ALTER TABLE disputes.cases
    ADD COLUMN IF NOT EXISTS pending_resolution text,
    ADD COLUMN IF NOT EXISTS pending_amount_minor bigint,
    ADD COLUMN IF NOT EXISTS pending_by bigint,
    ADD COLUMN IF NOT EXISTS pending_at timestamptz;

-- Authoritative transaction amount, copied from the transactions query when the dispute is
-- opened (integer minor units of `currency`). NULL on disputes opened before this column
-- existed and when the transactions service could not state an amount; the four-eyes
-- policy treats NULL as "unknown" and requires a second operator.
ALTER TABLE disputes.cases
    ADD COLUMN IF NOT EXISTS amount_minor bigint,
    ADD COLUMN IF NOT EXISTS currency text;

-- Named constraints, added only when missing so the script stays re-runnable.
DO $amount$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'cases_amount_positive' AND conrelid = 'disputes.cases'::regclass) THEN
        ALTER TABLE disputes.cases ADD CONSTRAINT cases_amount_positive CHECK (amount_minor IS NULL OR amount_minor > 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'cases_amount_has_currency' AND conrelid = 'disputes.cases'::regclass) THEN
        ALTER TABLE disputes.cases ADD CONSTRAINT cases_amount_has_currency CHECK ((amount_minor IS NULL) = (currency IS NULL));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'cases_currency_iso' AND conrelid = 'disputes.cases'::regclass) THEN
        ALTER TABLE disputes.cases ADD CONSTRAINT cases_currency_iso CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$');
    END IF;
END
$amount$;

-- Tamper-evident audit log of operator actions (see docs/audit-and-approvals.md).
-- Mirrored by backend/disputes-service/internal/audit and kept in step with the kyc
-- schema's audit tables.
CREATE TABLE IF NOT EXISTS disputes.audit_events (
	seq bigint PRIMARY KEY,
	hash_alg text NOT NULL,
	actor_id bigint NOT NULL,
	actor_roles jsonb NOT NULL,
	action text NOT NULL,
	subject_type text NOT NULL,
	subject_id text NOT NULL,
	before_state jsonb,
	after_state jsonb,
	request_id text NOT NULL DEFAULT '',
	trace_id text NOT NULL DEFAULT '',
	occurred_at timestamptz NOT NULL,
	prev_hash text NOT NULL CHECK (char_length(prev_hash) = 64),
	hash text NOT NULL UNIQUE CHECK (char_length(hash) = 64)
);
CREATE INDEX IF NOT EXISTS audit_events_subject_idx ON disputes.audit_events (subject_type, subject_id, seq DESC);
-- One row whose lock serialises appends, so the chain stays linear.
CREATE TABLE IF NOT EXISTS disputes.audit_chain_head (
	id smallint PRIMARY KEY CHECK (id = 1),
	seq bigint NOT NULL,
	hash text NOT NULL CHECK (char_length(hash) = 64)
);
INSERT INTO disputes.audit_chain_head (id, seq, hash) VALUES (1, 0, repeat('0', 64)) ON CONFLICT (id) DO NOTHING;
CREATE OR REPLACE FUNCTION disputes.audit_events_append_only() RETURNS trigger LANGUAGE plpgsql AS $fn$
BEGIN
	RAISE EXCEPTION 'disputes.audit_events is append-only' USING ERRCODE = 'integrity_constraint_violation';
END $fn$;
CREATE OR REPLACE TRIGGER audit_events_no_update_delete BEFORE UPDATE OR DELETE ON disputes.audit_events
	FOR EACH ROW EXECUTE FUNCTION disputes.audit_events_append_only();
CREATE OR REPLACE TRIGGER audit_events_no_truncate BEFORE TRUNCATE ON disputes.audit_events
	FOR EACH STATEMENT EXECUTE FUNCTION disputes.audit_events_append_only();
ALTER TABLE disputes.cases ADD COLUMN IF NOT EXISTS reason_code text NOT NULL DEFAULT '';
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'cases_reason_code' AND conrelid = 'disputes.cases'::regclass) THEN
        ALTER TABLE disputes.cases ADD CONSTRAINT cases_reason_code
            CHECK (reason_code = '' OR reason_code IN ('UNAUTHORIZED', 'DUPLICATE', 'NOT_RECEIVED', 'NOT_AS_DESCRIBED', 'CANCELLED', 'OTHER'));
    END IF;
END $$;
