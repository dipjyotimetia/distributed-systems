package main

import (
	"database/sql"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/postgres"
)

var testAuditKey = []byte("synthetic-audit-hmac-key-0123456789")

func mustStore(t testing.TB, db *sql.DB) *postgres.Store {
	t.Helper()
	s, err := postgres.New(db, testAuditKey)
	if err != nil {
		t.Fatal(err)
	}
	return s
}
