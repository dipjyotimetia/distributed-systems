package store

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/cards-service/internal/service"
	"github.com/google/uuid"
)

// TestAuthorizationClaimProtocol needs CARDS_TEST_DATABASE_URL; it skips without it.
func TestAuthorizationClaimProtocol(t *testing.T) {
	url := os.Getenv("CARDS_TEST_DATABASE_URL")
	if url == "" {
		t.Skip("CARDS_TEST_DATABASE_URL not set")
	}
	ctx := context.Background()
	db, err := Open(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	if err := db.Migrate(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.Migrate(ctx); err != nil {
		t.Fatalf("migrate is not idempotent: %v", err)
	}
	if err := db.Ping(ctx); err != nil {
		t.Fatal(err)
	}
	card := uuid.NewString()
	issued := time.Now().UTC().Truncate(time.Microsecond)
	if err := db.InsertCard(ctx, 7, service.Card{Token: card, AccountID: 4, LastFour: "4242", IssuedAt: issued}); err != nil {
		t.Fatal(err)
	}
	listed, err := db.ListCards(ctx, 7)
	if err != nil || len(listed) != 1 || !listed[0].IssuedAt.Equal(issued) || listed[0].LastFour != "4242" {
		t.Fatalf("listed %+v %v", listed, err)
	}
	item := service.Authorization{ID: service.OperationID(card, "k"), CardToken: card, Key: "k", Amount: "5.00", Merchant: "Cafe", State: service.StatePending, Reason: "pending"}

	if claimed, err := db.ClaimAuthorization(ctx, item, time.Minute); err != nil || !claimed {
		t.Fatalf("first claim: %v %v", claimed, err)
	}
	if claimed, err := db.ClaimAuthorization(ctx, item, time.Minute); err != nil || claimed {
		t.Fatalf("second claim must lose: %v %v", claimed, err)
	}
	if acquired, err := db.AcquireAuthorization(ctx, card, "k", time.Minute); err != nil || acquired {
		t.Fatalf("live lease must not be acquired: %v %v", acquired, err)
	}
	// Advancing without release keeps the lease.
	item.State = service.StateLedger
	if err := db.UpdateAuthorization(ctx, item, false); err != nil {
		t.Fatal(err)
	}
	if acquired, err := db.AcquireAuthorization(ctx, card, "k", time.Minute); err != nil || acquired {
		t.Fatalf("kept lease must not be acquired: %v %v", acquired, err)
	}
	if err := db.UpdateAuthorization(ctx, item, true); err != nil {
		t.Fatal(err)
	}
	if acquired, err := db.AcquireAuthorization(ctx, card, "k", time.Minute); err != nil || !acquired {
		t.Fatalf("released lease must be acquired: %v %v", acquired, err)
	}
	item.State, item.Approved, item.Reason = service.StateFinal, true, "approved"
	if err := db.UpdateAuthorization(ctx, item, true); err != nil {
		t.Fatal(err)
	}
	// A final row never changes again and can't be acquired.
	if err := db.UpdateAuthorization(ctx, service.Authorization{CardToken: card, Key: "k", State: service.StateFinal, Reason: "overwritten"}, true); err != nil {
		t.Fatal(err)
	}
	if acquired, err := db.AcquireAuthorization(ctx, card, "k", time.Minute); err != nil || acquired {
		t.Fatalf("final row acquired: %v %v", acquired, err)
	}
	found, ok, err := db.FindAuthorization(ctx, card, "k")
	if err != nil || !ok || found.State != service.StateFinal || !found.Approved || found.Reason != "approved" || found.ID != item.ID {
		t.Fatalf("found %+v %v %v", found, ok, err)
	}
}
