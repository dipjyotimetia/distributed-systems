package store

import (
	"context"
	"database/sql"
	"errors"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/cards-service/internal/service"
	_ "github.com/jackc/pgx/v5/stdlib"
)

type Store struct{ db *sql.DB }

func Open(url string) (*Store, error) {
	db, err := sql.Open("pgx", url)
	if err != nil {
		return nil, err
	}
	return &Store{db: db}, nil
}

func (s *Store) Close() error { return s.db.Close() }

// Ping checks database connectivity (used by the health endpoint).
func (s *Store) Ping(ctx context.Context) error { return s.db.PingContext(ctx) }

func (s *Store) Migrate(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, `
		-- The schema is normally pre-created and owned by the service role (see
		-- kubernetes/base/database/cards-bootstrap.sql). Only create it when missing, because
		-- CREATE SCHEMA checks database-level CREATE even with IF NOT EXISTS.
		DO $$ BEGIN
			IF to_regnamespace('cards') IS NULL THEN CREATE SCHEMA cards; END IF;
		END $$;
		CREATE TABLE IF NOT EXISTS cards.cards (
			token UUID PRIMARY KEY,
			customer_id BIGINT NOT NULL,
			account_id BIGINT NOT NULL,
			last_four CHAR(4) NOT NULL,
			created_at TIMESTAMPTZ NOT NULL DEFAULT now()
		);
		CREATE TABLE IF NOT EXISTS cards.authorizations (
			id UUID PRIMARY KEY,
			card_token UUID NOT NULL,
			idempotency_key TEXT NOT NULL,
			amount TEXT NOT NULL,
			merchant TEXT NOT NULL,
			approved BOOLEAN NOT NULL,
			reason TEXT NOT NULL,
			UNIQUE (card_token, idempotency_key)
		);
		-- Claim protocol (see service.Repository): rows written before it existed are final.
		ALTER TABLE cards.authorizations ADD COLUMN IF NOT EXISTS state TEXT NOT NULL DEFAULT 'FINAL';
		ALTER TABLE cards.authorizations ADD COLUMN IF NOT EXISTS lease_until TIMESTAMPTZ NOT NULL DEFAULT now();
		ALTER TABLE cards.authorizations ADD COLUMN IF NOT EXISTS merchant_category TEXT NOT NULL DEFAULT '';
		ALTER TABLE cards.cards ADD COLUMN IF NOT EXISTS status TEXT NOT NULL DEFAULT 'ACTIVE';
		DO $$ BEGIN
			IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'cards_status') THEN
				ALTER TABLE cards.cards ADD CONSTRAINT cards_status CHECK (status IN ('ACTIVE', 'FROZEN'));
			END IF;
		END $$;`)
	return err
}

// InsertCard stores a card. A zero IssuedAt is stored as the database's now(),
// never as year 0001.
func (s *Store) InsertCard(ctx context.Context, customer int64, card service.Card) error {
	var issued any
	if !card.IssuedAt.IsZero() {
		issued = card.IssuedAt.UTC()
	}
	_, err := s.db.ExecContext(ctx, `INSERT INTO cards.cards (token, customer_id, account_id, last_four, status, created_at)
		VALUES ($1,$2,$3,$4,$5,COALESCE($6::timestamptz, now()))`,
		card.Token, customer, card.AccountID, card.LastFour, storedStatus(card.Status), issued)
	return err
}

func (s *Store) ListCards(ctx context.Context, customer int64) ([]service.Card, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT token, account_id, last_four, status, created_at FROM cards.cards WHERE customer_id=$1 ORDER BY created_at DESC`, customer)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	cards := make([]service.Card, 0)
	for rows.Next() {
		var card service.Card
		if err := rows.Scan(&card.Token, &card.AccountID, &card.LastFour, &card.Status, &card.IssuedAt); err != nil {
			return nil, err
		}
		cards = append(cards, card)
	}
	return cards, rows.Err()
}

func (s *Store) FindCard(ctx context.Context, customer int64, token string) (service.Card, error) {
	var card service.Card
	err := s.db.QueryRowContext(ctx, `SELECT token, account_id, last_four, status, created_at FROM cards.cards WHERE token=$1 AND customer_id=$2`, token, customer).
		Scan(&card.Token, &card.AccountID, &card.LastFour, &card.Status, &card.IssuedAt)
	return card, err
}

func (s *Store) FindAuthorization(ctx context.Context, token, key string) (service.Authorization, bool, error) {
	item := service.Authorization{Key: key}
	err := s.db.QueryRowContext(ctx, `SELECT id, card_token, amount, merchant, merchant_category, approved, reason, state
		FROM cards.authorizations WHERE card_token=$1 AND idempotency_key=$2`, token, key).
		Scan(&item.ID, &item.CardToken, &item.Amount, &item.Merchant, &item.MerchantCategory, &item.Approved, &item.Reason, &item.State)
	if errors.Is(err, sql.ErrNoRows) {
		return service.Authorization{}, false, nil
	}
	return item, err == nil, err
}

// ClaimAuthorization inserts a PENDING row. ON CONFLICT DO NOTHING makes the unique
// (card_token, idempotency_key) constraint the arbiter between concurrent attempts.
func (s *Store) ClaimAuthorization(ctx context.Context, item service.Authorization, lease time.Duration) (bool, error) {
	result, err := s.db.ExecContext(ctx, `INSERT INTO cards.authorizations
		(id, card_token, idempotency_key, amount, merchant, merchant_category, approved, reason, state, lease_until)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9, now() + make_interval(secs => $10))
		ON CONFLICT DO NOTHING`,
		item.ID, item.CardToken, item.Key, item.Amount, item.Merchant, item.MerchantCategory, item.Approved, item.Reason, item.State, lease.Seconds())
	if err != nil {
		return false, err
	}
	inserted, err := result.RowsAffected()
	return inserted == 1, err
}

func (s *Store) AcquireAuthorization(ctx context.Context, token, key string, lease time.Duration) (bool, error) {
	result, err := s.db.ExecContext(ctx, `UPDATE cards.authorizations SET lease_until = now() + make_interval(secs => $3)
		WHERE card_token=$1 AND idempotency_key=$2 AND state <> 'FINAL' AND lease_until <= now()`, token, key, lease.Seconds())
	if err != nil {
		return false, err
	}
	updated, err := result.RowsAffected()
	return updated == 1, err
}

func (s *Store) UpdateAuthorization(ctx context.Context, item service.Authorization, release bool) error {
	_, err := s.db.ExecContext(ctx, `UPDATE cards.authorizations SET state=$3, approved=$4, reason=$5,
		lease_until = CASE WHEN $6 THEN now() ELSE lease_until END
		WHERE card_token=$1 AND idempotency_key=$2 AND state <> 'FINAL'`,
		item.CardToken, item.Key, item.State, item.Approved, item.Reason, release)
	return err
}

func (s *Store) SetCardStatus(ctx context.Context, customer int64, token, next string) (service.Card, error) {
	var card service.Card
	err := s.db.QueryRowContext(ctx, `UPDATE cards.cards SET status=$1 WHERE token=$2 AND customer_id=$3
		RETURNING token, account_id, last_four, status, created_at`, next, token, customer).
		Scan(&card.Token, &card.AccountID, &card.LastFour, &card.Status, &card.IssuedAt)
	return card, err
}

func storedStatus(status string) string {
	if status == "" {
		return service.StatusActive
	}
	return status
}
