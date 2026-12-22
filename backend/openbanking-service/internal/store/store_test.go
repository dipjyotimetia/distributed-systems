package store

import (
	"context"
	"errors"
	"os"
	"reflect"
	"slices"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/google/uuid"
)

func open(t *testing.T) *Postgres {
	t.Helper()
	url := os.Getenv("OPENBANKING_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("OPENBANKING_TEST_DATABASE_URL is not set")
	}
	ctx := context.Background()
	db, err := Open(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	cust = time.Now().UnixNano()
	other = cust + 1
	// Migrating twice must be a no-op.
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	return db
}

// Tests share one database with the httpapi tests and run in parallel with them,
// so they use customer ids of their own and never delete other rows.
var cust, other int64

func recipient(t *testing.T, db *Postgres, mtls string) domain.Recipient {
	t.Helper()
	r := domain.Recipient{ID: uuid.NewString(), ClientID: "rcp_" + uuid.NewString(), Name: "App", Active: true, CreatedAt: time.Now().UTC().Truncate(time.Microsecond)}
	if mtls == "" {
		r.SecretHash = "hash"
	} else {
		r.MTLSSubject, r.MTLSThumbprint = mtls, "thumb"
	}
	if _, err := db.CreateRecipient(context.Background(), r); err != nil {
		t.Fatal(err)
	}
	return r
}

func TestRecipients(t *testing.T) {
	db := open(t)
	ctx := context.Background()
	secretRec := recipient(t, db, "")
	subject := "cert-" + uuid.NewString()
	certRec := recipient(t, db, subject)
	if got, err := db.RecipientByMTLSSubject(context.Background(), subject); err != nil || got.MTLSThumbprint != "thumb" {
		t.Fatalf("thumbprint not stored: %+v %v", got, err)
	}

	got, err := db.RecipientByClientID(ctx, secretRec.ClientID)
	if err != nil || !reflect.DeepEqual(got.ID, secretRec.ID) || got.SecretHash != "hash" || got.MTLSSubject != "" || !got.Active {
		t.Fatalf("%+v %v", got, err)
	}
	active, err := db.ActiveRecipients(ctx)
	if err != nil || !slices.ContainsFunc(active, func(r domain.Recipient) bool { return r.ClientID == secretRec.ClientID }) {
		t.Fatalf("active recipients = %+v, %v", active, err)
	}
	if got, err = db.RecipientByMTLSSubject(ctx, subject); err != nil || got.ID != certRec.ID || got.SecretHash != "" {
		t.Fatalf("%+v %v", got, err)
	}
	if got, err = db.RecipientByID(ctx, certRec.ID); err != nil || got.ClientID != certRec.ClientID {
		t.Fatalf("%+v %v", got, err)
	}
	if _, err = db.RecipientByClientID(ctx, "nope"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("%v", err)
	}
	// Ids that are not UUIDs are not found rather than a database error.
	if _, err = db.RecipientByID(ctx, "x' OR 1=1 --"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("%v", err)
	}
	if _, err = db.Consent(ctx, "nope"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("%v", err)
	}
	if _, err = db.RevokeConsent(ctx, cust, "nope", time.Now()); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("%v", err)
	}
	if log, err := db.AccessLog(ctx, cust, "nope", 10); err != nil || len(log) != 0 {
		t.Fatalf("%v %v", log, err)
	}
	dup := domain.Recipient{ID: uuid.NewString(), ClientID: "rcp_" + uuid.NewString(), Name: "Dup", MTLSSubject: subject, Active: true, CreatedAt: time.Now()}
	if _, err = db.CreateRecipient(ctx, dup); !errors.Is(err, domain.ErrDuplicate) {
		t.Fatalf("duplicate mtls subject: %v", err)
	}
	// A recipient with no way to authenticate is refused by the schema.
	none := domain.Recipient{ID: uuid.NewString(), ClientID: "rcp_" + uuid.NewString(), Name: "None", Active: true, CreatedAt: time.Now()}
	if _, err = db.CreateRecipient(ctx, none); err == nil {
		t.Fatal("recipient without credentials stored")
	}
}

func newConsent(customer int64, rec domain.Recipient, created time.Time, d time.Duration) domain.Consent {
	return domain.Consent{
		ID: uuid.NewString(), CustomerID: customer, RecipientID: rec.ID,
		Scopes: []string{domain.ScopeAccountsBasicRead, domain.ScopeTransactionsRead}, AccountIDs: []int64{1, 2},
		Status: domain.StatusActive, CreatedAt: created, ExpiresAt: created.Add(d),
	}
}

func TestConsentLifecycle(t *testing.T) {
	db := open(t)
	ctx := context.Background()
	rec := recipient(t, db, "")
	now := time.Now().UTC().Truncate(time.Microsecond)

	c := newConsent(cust, rec, now, time.Hour)
	if _, err := db.CreateConsent(ctx, c); err != nil {
		t.Fatal(err)
	}
	got, err := db.Consent(ctx, c.ID)
	if err != nil || !reflect.DeepEqual(got.Scopes, c.Scopes) || !reflect.DeepEqual(got.AccountIDs, c.AccountIDs) || got.Status != domain.StatusActive || got.RevokedAt != nil || !got.ExpiresAt.Equal(c.ExpiresAt) {
		t.Fatalf("%+v %v", got, err)
	}
	if _, err = db.Consent(ctx, uuid.NewString()); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("%v", err)
	}

	newer := newConsent(cust, rec, now.Add(time.Minute), time.Hour)
	if _, err = db.CreateConsent(ctx, newer); err != nil {
		t.Fatal(err)
	}
	if _, err = db.CreateConsent(ctx, newConsent(other, rec, now, time.Hour)); err != nil {
		t.Fatal(err)
	}
	list, err := db.ConsentsByCustomer(ctx, cust)
	if err != nil || len(list) != 2 || list[0].ID != newer.ID {
		t.Fatalf("%+v %v", list, err)
	}

	// Another customer cannot revoke it; the owner can, and repeating is harmless.
	if _, err = db.RevokeConsent(ctx, other, c.ID, now); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("foreign revoke: %v", err)
	}
	if got, _ = db.Consent(ctx, c.ID); got.Status != domain.StatusActive {
		t.Fatal("foreign revoke took effect")
	}
	revokedAt := now.Add(time.Second)
	got, err = db.RevokeConsent(ctx, cust, c.ID, revokedAt)
	if err != nil || got.Status != domain.StatusRevoked || got.RevokedAt == nil || !got.RevokedAt.Equal(revokedAt) {
		t.Fatalf("%+v %v", got, err)
	}
	again, err := db.RevokeConsent(ctx, cust, c.ID, revokedAt.Add(time.Hour))
	if err != nil || !again.RevokedAt.Equal(revokedAt) {
		t.Fatalf("second revoke moved the timestamp: %+v %v", again, err)
	}
}

func TestExpiry(t *testing.T) {
	db := open(t)
	ctx := context.Background()
	rec := recipient(t, db, "")
	now := time.Now().UTC().Truncate(time.Microsecond)

	short := newConsent(cust, rec, now.Add(-2*time.Hour), time.Hour) // already past its end
	long := newConsent(cust, rec, now, time.Hour)
	for _, c := range []domain.Consent{short, long} {
		if _, err := db.CreateConsent(ctx, c); err != nil {
			t.Fatal(err)
		}
	}
	// An expired consent is not turned into REVOKED.
	got, err := db.RevokeConsent(ctx, cust, short.ID, now)
	if err != nil || got.Status != domain.StatusActive || got.EffectiveStatus(now) != domain.StatusExpired {
		t.Fatalf("%+v %v", got, err)
	}
	n, err := db.ExpireDue(ctx, now)
	if err != nil || n < 1 {
		t.Fatalf("expired %d %v", n, err)
	}
	if got, _ = db.Consent(ctx, short.ID); got.Status != domain.StatusExpired || got.RevokedAt != nil {
		t.Fatalf("%+v", got)
	}
	if got, _ = db.Consent(ctx, long.ID); got.Status != domain.StatusActive {
		t.Fatalf("%+v", got)
	}
}

func TestSharingPeriodConstraint(t *testing.T) {
	db := open(t)
	rec := recipient(t, db, "")
	now := time.Now().UTC().Truncate(time.Microsecond)
	if _, err := db.CreateConsent(context.Background(), newConsent(cust, rec, now, 366*24*time.Hour)); err == nil {
		t.Fatal("consent longer than 365 days stored")
	}
	if _, err := db.CreateConsent(context.Background(), newConsent(cust, rec, now, 365*24*time.Hour)); err != nil {
		t.Fatalf("365 days rejected: %v", err)
	}
}

func TestAccessLog(t *testing.T) {
	db := open(t)
	ctx := context.Background()
	rec := recipient(t, db, "")
	now := time.Now().UTC().Truncate(time.Microsecond)
	c := newConsent(cust, rec, now, time.Hour)
	if _, err := db.CreateConsent(ctx, c); err != nil {
		t.Fatal(err)
	}
	account := int64(2)
	entries := []domain.AccessEntry{
		{ConsentID: c.ID, RecipientID: rec.ID, CustomerID: cust, Endpoint: "/cds-au/v1/banking/accounts", Outcome: domain.OutcomeGranted, StatusCode: 200, AccessedAt: now},
		{ConsentID: c.ID, RecipientID: rec.ID, CustomerID: cust, Endpoint: "/cds-au/v1/banking/accounts/2/transactions", AccountID: &account, Outcome: domain.OutcomeDenied, Reason: "Invalid Banking Account", StatusCode: 404, AccessedAt: now.Add(time.Second)},
	}
	for _, e := range entries {
		if err := db.RecordAccess(ctx, e); err != nil {
			t.Fatal(err)
		}
	}
	got, err := db.AccessLog(ctx, cust, c.ID, 10)
	if err != nil || len(got) != 2 {
		t.Fatalf("%+v %v", got, err)
	}
	if got[0].Outcome != domain.OutcomeDenied || got[0].AccountID == nil || *got[0].AccountID != 2 || got[0].Reason != "Invalid Banking Account" || got[1].AccountID != nil {
		t.Errorf("%+v", got)
	}
	if other, err := db.AccessLog(ctx, other, c.ID, 10); err != nil || len(other) != 0 {
		t.Errorf("another customer reads the audit: %+v %v", other, err)
	}
	if limited, _ := db.AccessLog(ctx, cust, c.ID, 1); len(limited) != 1 {
		t.Errorf("limit ignored: %d", len(limited))
	}
	bad := entries[0]
	bad.Outcome = "MAYBE"
	if err := db.RecordAccess(ctx, bad); err == nil {
		t.Error("invalid outcome stored")
	}
}
