package audit

import "strings"

// ddlTemplate creates the audit tables in a service schema. It is idempotent so a
// service can run it at every start. The same statements live in
// kubernetes/overlays/full/schema.sql for disputes, whose schema is applied by SQL.
const ddlTemplate = `
		CREATE TABLE IF NOT EXISTS S.audit_events (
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
		CREATE INDEX IF NOT EXISTS audit_events_subject_idx ON S.audit_events (subject_type, subject_id, seq DESC);
		-- One row whose lock serialises appends, so the chain stays linear.
		CREATE TABLE IF NOT EXISTS S.audit_chain_head (
			id smallint PRIMARY KEY CHECK (id = 1),
			seq bigint NOT NULL,
			hash text NOT NULL CHECK (char_length(hash) = 64)
		);
		INSERT INTO S.audit_chain_head (id, seq, hash) VALUES (1, 0, repeat('0', 64)) ON CONFLICT (id) DO NOTHING;
		CREATE OR REPLACE FUNCTION S.audit_events_append_only() RETURNS trigger LANGUAGE plpgsql AS $fn$
		BEGIN
			RAISE EXCEPTION 'S.audit_events is append-only' USING ERRCODE = 'integrity_constraint_violation';
		END $fn$;
		CREATE OR REPLACE TRIGGER audit_events_no_update_delete BEFORE UPDATE OR DELETE ON S.audit_events
			FOR EACH ROW EXECUTE FUNCTION S.audit_events_append_only();
		CREATE OR REPLACE TRIGGER audit_events_no_truncate BEFORE TRUNCATE ON S.audit_events
			FOR EACH STATEMENT EXECUTE FUNCTION S.audit_events_append_only();`

// DDL returns the audit table definitions for a schema.
func DDL(schema string) string {
	if !schemaName.MatchString(schema) {
		panic("audit: invalid schema name " + schema)
	}
	return strings.ReplaceAll(ddlTemplate, "S.", schema+".")
}
