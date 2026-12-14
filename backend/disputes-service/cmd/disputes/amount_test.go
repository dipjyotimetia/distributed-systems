package main

import (
	"context"
	"database/sql"
	"fmt"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/approval"
	casesmodel "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/cases"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/httpapi"
)

// amountTransfers answers every lookup with a completed transfer of a fixed amount.
type amountTransfers struct {
	minor    int64
	currency string
}

func (s amountTransfers) Lookup(_ context.Context, _ string, id int64) (httpapi.TransferView, error) {
	return httpapi.TransferView{ID: id, UserID: 7, Type: "TRANSFER", Status: "COMPLETED", AmountMinor: s.minor, Currency: s.currency}, nil
}

// TestAuthoritativeAmountDrivesFourEyes files disputes through the HTTP API so the
// amount comes from the transactions lookup, then checks that the threshold is applied to
// it and not to the amount an operator declares.
func TestAuthoritativeAmountDrivesFourEyes(t *testing.T) {
	dsn := os.Getenv("DISPUTES_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("DISPUTES_TEST_DATABASE_URL is required for PostgreSQL tests")
	}
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	migrateTestDatabase(t, db)
	base := time.Now().UnixNano()
	t.Cleanup(func() {
		cleanup, err := sql.Open("pgx", dsn)
		if err != nil {
			t.Error(err)
			return
		}
		defer cleanup.Close()
		for _, statement := range []string{
			"DELETE FROM disputes.signal_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.workflow_outbox WHERE case_id IN (SELECT id FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2)",
			"DELETE FROM disputes.cases WHERE transfer_id BETWEEN $1 AND $2",
		} {
			if _, err := cleanup.ExecContext(ctx, statement, base, base+50); err != nil {
				t.Error(err)
			}
		}
	})
	s := mustStore(t, db)
	policy, err := approval.ParseThreshold("50000")
	if err != nil {
		t.Fatal(err)
	}
	if policy, err = policy.WithCurrency(""); err != nil {
		t.Fatal(err)
	}
	operators := map[int64]bool{8: true, 12: true}
	routesFor := func(lookup httpapi.TransferLookup) http.Handler {
		return httpapi.New(db, s, testKey, operators, lookup, 24*time.Hour).WithFourEyes(policy).Routes()
	}
	first, customer := signed(t, "8"), signed(t, "7")
	const queue = "/api/v1/operations/disputes"
	file := func(routes http.Handler, id int64) casesmodel.Case {
		response := call(routes, "POST", "/api/v1/disputes", customer, fmt.Sprintf(`{"transferId":%d,"reason":"Not mine"}`, id))
		expect(t, response, 201)
		return parse[casesmodel.Case](t, response)
	}
	signals := func(c casesmodel.Case) int {
		var n int
		if err := db.QueryRowContext(ctx, "SELECT count(*) FROM disputes.signal_outbox WHERE case_id=$1", c.ID).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}

	// The authoritative amount is stored and read back through the API.
	small := file(routesFor(amountTransfers{minor: 49999, currency: "AUD"}), base+1)
	if small.AmountMinor == nil || *small.AmountMinor != 49999 || small.Currency == nil || *small.Currency != "AUD" {
		t.Fatalf("stored amount %+v", small)
	}
	routes := routesFor(amountTransfers{})
	// Below the threshold one operator resolves it, whatever amount they declare.
	resolved := call(routes, "POST", fmt.Sprintf("%s/%d/resolve", queue, small.ID), first, `{"resolution":"Refund","amountMinor":99999999}`)
	expect(t, resolved, 200)
	if c := parse[casesmodel.Case](t, resolved); c.Status != "RESOLVED" || c.Pending != nil {
		t.Fatalf("below-threshold dispute %+v", c)
	}
	if signals(small) != 1 {
		t.Fatal("the resolution did not queue the workflow signal")
	}

	// At the threshold a declared low amount cannot bypass four-eyes.
	atLimit := file(routesFor(amountTransfers{minor: 50000, currency: "AUD"}), base+2)
	proposed := call(routes, "POST", fmt.Sprintf("%s/%d/resolve", queue, atLimit.ID), first, `{"resolution":"Refund","amountMinor":1}`)
	expect(t, proposed, 202)
	if c := parse[casesmodel.Case](t, proposed); c.Pending == nil || c.Pending.AmountMinor == nil || *c.Pending.AmountMinor != 1 ||
		c.AmountMinor == nil || *c.AmountMinor != 50000 {
		t.Fatalf("proposal %+v", c)
	}
	if signals(atLimit) != 0 {
		t.Fatal("a low declared amount resolved a high-value dispute")
	}
	// The audit state records both the declared and the authoritative amount.
	events := parse[auditPage](t, call(routes, "GET", fmt.Sprintf("/api/v1/operations/disputes/audit/events?subjectType=dispute&subjectId=%d", atLimit.ID), first, ""))
	if len(events.Items) != 1 {
		t.Fatalf("audit events %+v", events.Items)
	}
	after := string(events.Items[0].After)
	if !strings.Contains(after, `"amountMinor":1`) || !strings.Contains(after, `"transactionAmountMinor":50000`) || !strings.Contains(after, `"currency":"AUD"`) {
		t.Fatalf("audit state %s", after)
	}

	// The threshold is in AUD: a GBP amount under the number is not comparable, so it
	// needs a second operator.
	pounds := file(routesFor(amountTransfers{minor: 100, currency: "GBP"}), base+5)
	expect(t, call(routes, "POST", fmt.Sprintf("%s/%d/resolve", queue, pounds.ID), first, `{"resolution":"Refund"}`), 202)
	if signals(pounds) != 0 {
		t.Fatal("a GBP amount was compared with the AUD threshold")
	}

	// A transactions service that states no amount leaves the dispute without one,
	// and the policy fails closed (the same as a dispute opened before the column existed).
	unknown := file(routesFor(amountTransfers{}), base+3)
	if unknown.AmountMinor != nil || unknown.Currency != nil {
		t.Fatalf("unexpected amount %+v", unknown)
	}
	expect(t, call(routes, "POST", fmt.Sprintf("%s/%d/resolve", queue, unknown.ID), first, `{"resolution":"Refund","amountMinor":1}`), 202)
	if signals(unknown) != 0 {
		t.Fatal("an unknown amount resolved the dispute with one operator")
	}

	// A stored amount is never zero, and Create does not store half an amount.
	if _, err := db.ExecContext(ctx, "UPDATE disputes.cases SET amount_minor=0 WHERE id=$1", unknown.ID); err == nil {
		t.Fatal("a zero amount was accepted")
	}
	odd, _, err := s.Create(ctx, 7, base+4, "No currency", time.Hour, &casesmodel.Amount{MinorUnits: 100}, "")
	if err != nil || odd.AmountMinor != nil || odd.Currency != nil {
		t.Fatalf("amount without currency stored: %+v %v", odd, err)
	}
}
