// Package store persists recipients, consents and the data-access audit in the
// service's own Postgres schema.
package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/jackc/pgx/v5/pgconn"
	_ "github.com/jackc/pgx/v5/stdlib"
)

type Postgres struct{ db *sql.DB }

var _ domain.Repository = (*Postgres)(nil)

func Open(url string) (*Postgres, error) {
	db, err := sql.Open("pgx", url)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(8)
	return &Postgres{db: db}, nil
}

func (s *Postgres) Close() error { return s.db.Close() }

// Ping checks database connectivity (used by the health endpoints).
func (s *Postgres) Ping(ctx context.Context) error { return s.db.PingContext(ctx) }

func (s *Postgres) Migrate(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, `
		-- Serialise concurrent migrations (replicas, parallel test packages): the statements
		-- below run in one implicit transaction, so the lock is held until they finish.
		SELECT pg_advisory_xact_lock(7270001);
		-- The schema is normally pre-created and owned by the service role (see
		-- kubernetes/base/database/openbanking-bootstrap.sql). Only create it when
		-- missing, because CREATE SCHEMA checks database-level CREATE even with IF NOT EXISTS.
		DO $$ BEGIN
			IF to_regnamespace('openbanking') IS NULL THEN CREATE SCHEMA openbanking; END IF;
		END $$;
		CREATE TABLE IF NOT EXISTS openbanking.recipients (
			id UUID PRIMARY KEY,
			client_id TEXT NOT NULL UNIQUE,
			name TEXT NOT NULL,
			secret_hash TEXT,
			mtls_subject TEXT UNIQUE,
			mtls_thumbprint TEXT,
			active BOOLEAN NOT NULL DEFAULT TRUE,
			created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
			CHECK (secret_hash IS NOT NULL OR mtls_subject IS NOT NULL)
		);
		ALTER TABLE openbanking.recipients ADD COLUMN IF NOT EXISTS mtls_thumbprint TEXT;
		CREATE TABLE IF NOT EXISTS openbanking.consents (
			id UUID PRIMARY KEY,
			customer_id BIGINT NOT NULL,
			recipient_id UUID NOT NULL REFERENCES openbanking.recipients(id),
			scopes JSONB NOT NULL,
			account_ids JSONB NOT NULL,
			status TEXT NOT NULL CHECK (status IN ('ACTIVE','REVOKED','EXPIRED')),
			created_at TIMESTAMPTZ NOT NULL,
			expires_at TIMESTAMPTZ NOT NULL,
			revoked_at TIMESTAMPTZ,
			CHECK (expires_at > created_at AND expires_at <= created_at + interval '365 days')
		);
		CREATE INDEX IF NOT EXISTS consents_customer_idx ON openbanking.consents (customer_id, created_at DESC);
		CREATE TABLE IF NOT EXISTS openbanking.data_access_log (
			id BIGSERIAL PRIMARY KEY,
			consent_id UUID NOT NULL REFERENCES openbanking.consents(id),
			recipient_id UUID NOT NULL REFERENCES openbanking.recipients(id),
			customer_id BIGINT NOT NULL,
			endpoint TEXT NOT NULL,
			account_id BIGINT,
			outcome TEXT NOT NULL CHECK (outcome IN ('GRANTED','DENIED')),
			reason TEXT NOT NULL DEFAULT '',
			status_code INT NOT NULL,
			accessed_at TIMESTAMPTZ NOT NULL
		);
		CREATE INDEX IF NOT EXISTS data_access_log_consent_idx ON openbanking.data_access_log (consent_id, accessed_at DESC);`)
	return err
}

func (s *Postgres) CreateRecipient(ctx context.Context, r domain.Recipient) (domain.Recipient, error) {
	_, err := s.db.ExecContext(ctx, `INSERT INTO openbanking.recipients (id, client_id, name, secret_hash, mtls_subject, mtls_thumbprint, active, created_at)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8)`, r.ID, r.ClientID, r.Name, nullable(r.SecretHash), nullable(r.MTLSSubject), nullable(r.MTLSThumbprint), r.Active, r.CreatedAt)
	var pgErr *pgconn.PgError
	if errors.As(err, &pgErr) && pgErr.Code == "23505" {
		return domain.Recipient{}, domain.ErrDuplicate
	}
	return r, err
}

const recipientColumns = `id, client_id, name, COALESCE(secret_hash,''), COALESCE(mtls_subject,''), COALESCE(mtls_thumbprint,''), active, created_at`

func (s *Postgres) recipient(ctx context.Context, where string, arg any) (domain.Recipient, error) {
	var r domain.Recipient
	err := s.db.QueryRowContext(ctx, `SELECT `+recipientColumns+` FROM openbanking.recipients WHERE `+where, arg).
		Scan(&r.ID, &r.ClientID, &r.Name, &r.SecretHash, &r.MTLSSubject, &r.MTLSThumbprint, &r.Active, &r.CreatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return domain.Recipient{}, domain.ErrNotFound
	}
	return r, err
}

// ActiveRecipients lists the recipients that can receive a consent, by name.
func (s *Postgres) ActiveRecipients(ctx context.Context) ([]domain.Recipient, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT client_id, name FROM openbanking.recipients WHERE active ORDER BY name, client_id LIMIT 200`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []domain.Recipient
	for rows.Next() {
		r := domain.Recipient{Active: true}
		if err := rows.Scan(&r.ClientID, &r.Name); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

func (s *Postgres) RecipientByID(ctx context.Context, id string) (domain.Recipient, error) {
	if !domain.ValidID(id) {
		return domain.Recipient{}, domain.ErrNotFound
	}
	return s.recipient(ctx, `id=$1`, id)
}

func (s *Postgres) RecipientByClientID(ctx context.Context, clientID string) (domain.Recipient, error) {
	return s.recipient(ctx, `client_id=$1`, clientID)
}

func (s *Postgres) RecipientByMTLSSubject(ctx context.Context, subject string) (domain.Recipient, error) {
	return s.recipient(ctx, `mtls_subject=$1`, subject)
}

func (s *Postgres) CreateConsent(ctx context.Context, c domain.Consent) (domain.Consent, error) {
	scopes, _ := json.Marshal(c.Scopes)
	accounts, _ := json.Marshal(c.AccountIDs)
	_, err := s.db.ExecContext(ctx, `INSERT INTO openbanking.consents (id, customer_id, recipient_id, scopes, account_ids, status, created_at, expires_at)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8)`, c.ID, c.CustomerID, c.RecipientID, scopes, accounts, c.Status, c.CreatedAt, c.ExpiresAt)
	return c, err
}

const consentColumns = `id, customer_id, recipient_id, scopes, account_ids, status, created_at, expires_at, revoked_at`

type scanner interface{ Scan(...any) error }

func scanConsent(row scanner) (domain.Consent, error) {
	var (
		c                domain.Consent
		scopes, accounts []byte
		revoked          sql.NullTime
	)
	if err := row.Scan(&c.ID, &c.CustomerID, &c.RecipientID, &scopes, &accounts, &c.Status, &c.CreatedAt, &c.ExpiresAt, &revoked); err != nil {
		return domain.Consent{}, err
	}
	if err := json.Unmarshal(scopes, &c.Scopes); err != nil {
		return domain.Consent{}, err
	}
	if err := json.Unmarshal(accounts, &c.AccountIDs); err != nil {
		return domain.Consent{}, err
	}
	if revoked.Valid {
		t := revoked.Time
		c.RevokedAt = &t
	}
	return c, nil
}

func (s *Postgres) Consent(ctx context.Context, id string) (domain.Consent, error) {
	if !domain.ValidID(id) {
		return domain.Consent{}, domain.ErrNotFound
	}
	c, err := scanConsent(s.db.QueryRowContext(ctx, `SELECT `+consentColumns+` FROM openbanking.consents WHERE id=$1`, id))
	if errors.Is(err, sql.ErrNoRows) {
		return domain.Consent{}, domain.ErrNotFound
	}
	return c, err
}

func (s *Postgres) ConsentsByCustomer(ctx context.Context, customerID int64) ([]domain.Consent, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT `+consentColumns+` FROM openbanking.consents WHERE customer_id=$1 ORDER BY created_at DESC, id LIMIT 200`, customerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []domain.Consent
	for rows.Next() {
		c, err := scanConsent(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

func (s *Postgres) RevokeConsent(ctx context.Context, customerID int64, id string, now time.Time) (domain.Consent, error) {
	if !domain.ValidID(id) {
		return domain.Consent{}, domain.ErrNotFound
	}
	if _, err := s.db.ExecContext(ctx, `UPDATE openbanking.consents SET status='REVOKED', revoked_at=$3
		WHERE id=$1 AND customer_id=$2 AND status='ACTIVE' AND expires_at > $3`, id, customerID, now); err != nil {
		return domain.Consent{}, err
	}
	c, err := s.Consent(ctx, id)
	if err != nil {
		return domain.Consent{}, err
	}
	if c.CustomerID != customerID {
		return domain.Consent{}, domain.ErrNotFound
	}
	return c, nil
}

func (s *Postgres) UpdateConsent(ctx context.Context, c domain.Consent, now time.Time) (domain.Consent, error) {
	if !domain.ValidID(c.ID) {
		return domain.Consent{}, domain.ErrNotFound
	}
	scopes, _ := json.Marshal(c.Scopes)
	accounts, _ := json.Marshal(c.AccountIDs)
	result, err := s.db.ExecContext(ctx, `UPDATE openbanking.consents SET scopes=$1, account_ids=$2, expires_at=$3
		WHERE id=$4 AND customer_id=$5 AND status='ACTIVE' AND expires_at > $6`,
		scopes, accounts, c.ExpiresAt, c.ID, c.CustomerID, now)
	if err != nil {
		return domain.Consent{}, err
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return domain.Consent{}, err
	}
	if updated == 1 {
		return s.Consent(ctx, c.ID)
	}
	existing, err := s.Consent(ctx, c.ID)
	if err != nil || existing.CustomerID != c.CustomerID {
		return domain.Consent{}, domain.ErrNotFound
	}
	return domain.Consent{}, domain.ErrInactive
}

func (s *Postgres) ExpireDue(ctx context.Context, now time.Time) (int64, error) {
	result, err := s.db.ExecContext(ctx, `UPDATE openbanking.consents SET status='EXPIRED' WHERE status='ACTIVE' AND expires_at <= $1`, now)
	if err != nil {
		return 0, err
	}
	return result.RowsAffected()
}

func (s *Postgres) RecordAccess(ctx context.Context, e domain.AccessEntry) error {
	_, err := s.db.ExecContext(ctx, `INSERT INTO openbanking.data_access_log
		(consent_id, recipient_id, customer_id, endpoint, account_id, outcome, reason, status_code, accessed_at)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9)`,
		e.ConsentID, e.RecipientID, e.CustomerID, e.Endpoint, e.AccountID, e.Outcome, e.Reason, e.StatusCode, e.AccessedAt)
	return err
}

func (s *Postgres) AccessLog(ctx context.Context, customerID int64, consentID string, limit int) ([]domain.AccessEntry, error) {
	if !domain.ValidID(consentID) {
		return nil, nil
	}
	rows, err := s.db.QueryContext(ctx, `SELECT id, consent_id, recipient_id, customer_id, endpoint, account_id, outcome, reason, status_code, accessed_at
		FROM openbanking.data_access_log WHERE consent_id=$1 AND customer_id=$2 ORDER BY accessed_at DESC, id DESC LIMIT $3`, consentID, customerID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []domain.AccessEntry
	for rows.Next() {
		var (
			e       domain.AccessEntry
			account sql.NullInt64
		)
		if err := rows.Scan(&e.ID, &e.ConsentID, &e.RecipientID, &e.CustomerID, &e.Endpoint, &account, &e.Outcome, &e.Reason, &e.StatusCode, &e.AccessedAt); err != nil {
			return nil, err
		}
		if account.Valid {
			e.AccountID = &account.Int64
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

func nullable(s string) any {
	if s == "" {
		return nil
	}
	return s
}
