package integration

import (
	"context"
	"fmt"
	"net/http"
	"strings"

	"go.temporal.io/sdk/workflow"
	"microsvc/integration/temporal/openapi/accounts"
)

type accountStatement struct {
	AccountID, UserID       int64
	AccountType, ExportedAt string
	Balance                 float64
}

func StatementJourney(ctx workflow.Context, input Input) ([]BoundaryEvidence, error) {
	var a *Activities
	writes := workflow.WithActivityOptions(ctx, mutationOptions())
	reads := workflow.WithActivityOptions(ctx, evidenceOptions())
	var userID, accountID int64
	if err := workflow.ExecuteActivity(writes, a.Register, input).Get(ctx, &userID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.CreateAccount, input, "SAVINGS", 40).Get(ctx, &accountID); err != nil {
		return nil, err
	}
	var key string
	if err := workflow.ExecuteActivity(writes, a.ExportStatement, input, accountID).Get(ctx, &key); err != nil {
		return nil, err
	}
	var statement BoundaryEvidence
	if err := workflow.ExecuteActivity(reads, a.VerifyStoredStatement, key, userID, accountID).Get(ctx, &statement); err != nil {
		return nil, err
	}
	return []BoundaryEvidence{statement}, nil
}

func (a *Activities) ExportStatement(ctx context.Context, input Input, accountID int64) (string, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return "", err
	}
	client, err := a.accountsAPI()
	if err != nil {
		return "", err
	}
	response, err := client.ExportStatementWithResponse(ctx, accountID, accounts.RequestEditorFn(bearer(token)))
	if err != nil {
		return "", fmt.Errorf("POST /api/v1/accounts/%d/export-statement request failed", accountID)
	}
	status, key, _, err := statementFrom(response.JSON200)
	prefix := fmt.Sprintf("statements/account-%d/", accountID)
	if response.StatusCode() != http.StatusOK || err != nil || status != "exported" || !strings.HasPrefix(key, prefix) ||
		!strings.HasSuffix(key, ".json") || strings.Contains(strings.TrimPrefix(key, prefix), "/") {
		return "", fmt.Errorf("statement response did not identify the exported account object")
	}
	return key, nil
}

func (a *Activities) VerifyStoredStatement(ctx context.Context, key string, userID, accountID int64) (BoundaryEvidence, error) {
	var stored accountStatement
	if err := call(ctx, a.Deliveries, "/statements-test/"+key, "", nil, 200, &stored); err != nil {
		return BoundaryEvidence{}, err
	}
	if stored.AccountID != accountID || stored.UserID != userID || stored.Balance != 40 || stored.AccountType != "SAVINGS" || stored.ExportedAt == "" {
		return BoundaryEvidence{}, fmt.Errorf("stored statement did not match the source account")
	}
	return BoundaryEvidence{"S3 statement", "one object containing the owned savings account and USD 40",
		"read back the statement by returned key and verified ownership, type and balance"}, nil
}

func (a *Activities) VerifyFinancialEnrichment(ctx context.Context) (BoundaryEvidence, error) {
	var attempts map[string][]int
	if err := call(ctx, a.Deliveries, "/financial-evidence", "", nil, 200, &attempts); err != nil {
		return BoundaryEvidence{}, err
	}
	expected := map[string]int{
		"/plaid/sandbox/public_token/create": 200,
		"/plaid/item/public_token/exchange":  200,
		"/plaid/accounts/balance/get":        200,
		"/exchange":                          200,
		"/ratings":                           503,
	}
	for path, status := range expected {
		if len(attempts[path]) == 0 {
			return BoundaryEvidence{}, fmt.Errorf("missing financial enrichment evidence for %s", path)
		}
		for _, observed := range attempts[path] {
			if observed != status {
				return BoundaryEvidence{}, fmt.Errorf("financial enrichment request to %s was answered %d, want %d (malformed request or wrong status)", path, observed, status)
			}
		}
	}
	return BoundaryEvidence{"Financial enrichment", "Plaid and exchange rate requests succeed while ratings fail",
		"fixture received well-formed Plaid token, balance, exchange rate and ratings requests; each was answered with its expected status"}, nil
}
