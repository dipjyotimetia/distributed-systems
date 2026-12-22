package integration

import (
	"context"
	"fmt"
	"net/http"
	"os/exec"
	"strconv"
	"strings"
	"time"

	openapi_types "github.com/oapi-codegen/runtime/types"
	"go.temporal.io/sdk/workflow"
	"microsvc/integration/temporal/openapi/accounts"
)

const (
	statementOpening = 50
	statementDeposit = 30
	// A running worker dispatches a queued job within seconds.
	statementJobLimit = 45 * time.Second
	// The replacement worker must start its JVM before it can dispatch.
	statementRecoveryLimit = 90 * time.Second
)

// periodJob identifies a v2 statement job and the period it was asked to cover.
type periodJob struct {
	ID         string
	Start, End time.Time
}

// StatementJobJourney exercises the asynchronous v2 statement jobs: the
// outbox dispatch into the statementExportV1 workflow on the statement worker,
// the generated document, per-download ownership checks and recovery after the
// worker was down while a job was queued.
func StatementJobJourney(ctx workflow.Context, input Input) ([]BoundaryEvidence, error) {
	var a *Activities
	writes := workflow.WithActivityOptions(ctx, mutationOptions())
	reads := workflow.WithActivityOptions(ctx, evidenceOptions())
	other := Input{User: input.User + "b"}
	var accountID int64
	if err := workflow.ExecuteActivity(writes, a.Register, input).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.Register, other).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.CreateAccount, input, "CHECKING", statementOpening).Get(ctx, &accountID); err != nil {
		return nil, err
	}
	var deposit ledgerEntry
	movement := ledgerMovement{"/api/v1/transactions/deposit", "DEPOSIT", statementDeposit}
	if err := workflow.ExecuteActivity(writes, a.MoveFunds, input, accountID, movement).Get(ctx, &deposit); err != nil {
		return nil, err
	}

	var job periodJob
	if err := workflow.ExecuteActivity(writes, a.CreatePeriodStatementJob, input, accountID).Get(ctx, &job); err != nil {
		return nil, err
	}
	ready := workflow.WithActivityOptions(ctx, pollOptions(statementJobLimit))
	if err := workflow.ExecuteActivity(ready, a.AwaitStatementJob, input, accountID, job.ID, "READY", int(statementJobLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}
	var document BoundaryEvidence
	if err := workflow.ExecuteActivity(reads, a.VerifyPeriodStatement, input, accountID, job, statementOpening, deposit).Get(ctx, &document); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertForeignStatementJob, other, accountID, job.ID).Get(ctx, nil); err != nil {
		return nil, err
	}

	// The worker is down while the next job is created, so only the outbox row
	// and the QUEUED job survive until the replacement worker starts.
	if err := workflow.ExecuteActivity(writes, a.ControlStatementWorker, "stop").Get(ctx, nil); err != nil {
		return nil, err
	}
	var queued periodJob
	if err := workflow.ExecuteActivity(writes, a.CreatePeriodStatementJob, input, accountID).Get(ctx, &queued); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertStatementJobQueued, input, accountID, queued.ID).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.ControlStatementWorker, "start").Get(ctx, nil); err != nil {
		return nil, err
	}
	recovered := workflow.WithActivityOptions(ctx, pollOptions(statementRecoveryLimit))
	if err := workflow.ExecuteActivity(recovered, a.AwaitStatementJob, input, accountID, queued.ID, "READY", int(statementRecoveryLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}
	var replay BoundaryEvidence
	if err := workflow.ExecuteActivity(reads, a.VerifyPeriodStatement, input, accountID, queued, statementOpening, deposit).Get(ctx, &replay); err != nil {
		return nil, err
	}
	return []BoundaryEvidence{document, {
		Boundary: "Statement job ownership",
		Expected: "another customer cannot read, download or create jobs on the account, and anonymous reads are rejected",
		Observed: "job status, download and job creation returned HTTP 404 for the second user; the status read without a token returned HTTP 401",
	}, replay}, nil
}

// jobSession is the accounts client of one signed-in customer.
type jobSession struct {
	client *accounts.ClientWithResponses
	token  string
}

func (s jobSession) editor() accounts.RequestEditorFn {
	return accounts.RequestEditorFn(bearer(s.token))
}

func (a *Activities) statementJobs(ctx context.Context, input Input) (jobSession, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return jobSession{}, err
	}
	client, err := a.accountsAPI()
	if err != nil {
		return jobSession{}, err
	}
	return jobSession{client, token}, nil
}

func parseJobID(id string) (openapi_types.UUID, error) {
	var parsed openapi_types.UUID
	if err := parsed.UnmarshalText([]byte(id)); err != nil {
		return parsed, fmt.Errorf("statement job ID is not a UUID")
	}
	return parsed, nil
}

// CreatePeriodStatementJob asks for the whole posting history of the account
// that exists so far. The period comes from the service's own clock and
// coverage start, so host clock skew cannot place the end in the future.
func (a *Activities) CreatePeriodStatementJob(ctx context.Context, input Input, accountID int64) (periodJob, error) {
	session, err := a.statementJobs(ctx, input)
	if err != nil {
		return periodJob{}, err
	}
	balances, err := session.client.GetExactBalancesWithResponse(ctx, accountID, session.editor())
	if err != nil {
		return periodJob{}, fmt.Errorf("GET /api/v2/accounts/%d/balances request failed", accountID)
	}
	if balances.StatusCode() != http.StatusOK || balances.JSON200 == nil || balances.JSON200.PostingCoverageStart == nil {
		return periodJob{}, unexpectedStatus(http.MethodGet, fmt.Sprintf("/api/v2/accounts/%d/balances", accountID), balances.StatusCode(), http.StatusOK)
	}
	period := accounts.StatementPeriod{Start: balances.JSON200.PostingCoverageStart.UTC(), End: balances.JSON200.AsOf.UTC()}
	path := fmt.Sprintf("/api/v2/accounts/%d/statement-jobs", accountID)
	created, err := session.client.CreatePeriodStatementWithResponse(ctx, accountID, period, session.editor())
	if err != nil {
		return periodJob{}, fmt.Errorf("POST %s request failed", path)
	}
	if created.StatusCode() != http.StatusAccepted {
		return periodJob{}, unexpectedStatus(http.MethodPost, path, created.StatusCode(), http.StatusAccepted)
	}
	if created.JSON202 == nil || created.JSON202.Status != "QUEUED" {
		return periodJob{}, fmt.Errorf("new statement job must be QUEUED")
	}
	id := created.JSON202.Id.String()
	if location := created.HTTPResponse.Header.Get("Location"); location != path+"/"+id {
		return periodJob{}, fmt.Errorf("statement job Location did not identify the new job")
	}
	return periodJob{ID: id, Start: period.Start, End: period.End}, nil
}

func (a *Activities) statementJobStatus(ctx context.Context, session jobSession, accountID int64, id string) (string, error) {
	jobID, err := parseJobID(id)
	if err != nil {
		return "", err
	}
	path := fmt.Sprintf("/api/v2/accounts/%d/statement-jobs/%s", accountID, id)
	result, err := session.client.GetPeriodStatementWithResponse(ctx, accountID, jobID, session.editor())
	if err != nil {
		return "", fmt.Errorf("GET %s request failed", path)
	}
	if result.StatusCode() != http.StatusOK || result.JSON200 == nil {
		return "", unexpectedStatus(http.MethodGet, path, result.StatusCode(), http.StatusOK)
	}
	if result.JSON200.Id != jobID {
		return "", fmt.Errorf("statement job status identified a different job")
	}
	return result.JSON200.Status, nil
}

// AwaitStatementJob polls the job until it reaches the wanted state. A FAILED
// or EXPIRED job can never become READY, so those end polling immediately.
func (a *Activities) AwaitStatementJob(ctx context.Context, input Input, accountID int64, id, want string, limitSeconds int) error {
	session, err := a.statementJobs(ctx, input)
	if err != nil {
		return err
	}
	return pollUntil(ctx, time.Duration(limitSeconds)*time.Second, time.Second, func(ctx context.Context) (bool, error) {
		status, err := a.statementJobStatus(ctx, session, accountID, id)
		switch {
		case err != nil:
			return false, err
		case status == want:
			return true, nil
		case status == "FAILED" || status == "EXPIRED":
			return false, permanent(fmt.Errorf("statement job ended as %s while waiting for %s", status, want))
		}
		return false, fmt.Errorf("statement job is %s", status)
	})
}

// AssertStatementJobQueued checks that a job created while the worker is down
// stays QUEUED and refuses to download until a worker dispatches it.
func (a *Activities) AssertStatementJobQueued(ctx context.Context, input Input, accountID int64, id string) error {
	session, err := a.statementJobs(ctx, input)
	if err != nil {
		return err
	}
	jobID, err := parseJobID(id)
	if err != nil {
		return err
	}
	for range 3 {
		status, err := a.statementJobStatus(ctx, session, accountID, id)
		if err != nil {
			return err
		}
		if status != "QUEUED" {
			return fmt.Errorf("statement job left QUEUED to %s while the worker was stopped", status)
		}
		download, err := session.client.DownloadPeriodStatementWithResponse(ctx, accountID, jobID, session.editor())
		if err != nil {
			return fmt.Errorf("GET /api/v2/accounts/%d/statement-jobs/%s/download request failed", accountID, id)
		}
		if download.StatusCode() != http.StatusConflict {
			return unexpectedStatus(http.MethodGet, fmt.Sprintf("/api/v2/accounts/%d/statement-jobs/{jobId}/download", accountID), download.StatusCode(), http.StatusConflict)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
	return nil
}

func decimalValue(value string) (float64, error) {
	number, err := strconv.ParseFloat(value, 64)
	if err != nil {
		return 0, fmt.Errorf("amount %q is not a decimal", value)
	}
	return number, nil
}

// VerifyPeriodStatement downloads a READY job and compares the document with
// the ledger entry and the exact balance of the account.
func (a *Activities) VerifyPeriodStatement(ctx context.Context, input Input, accountID int64, job periodJob, opening int, deposit ledgerEntry) (BoundaryEvidence, error) {
	session, err := a.statementJobs(ctx, input)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	jobID, err := parseJobID(job.ID)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	path := fmt.Sprintf("/api/v2/accounts/%d/statement-jobs/%s/download", accountID, job.ID)
	download, err := session.client.DownloadPeriodStatementWithResponse(ctx, accountID, jobID, session.editor())
	if err != nil {
		return BoundaryEvidence{}, fmt.Errorf("GET %s request failed", path)
	}
	if download.StatusCode() != http.StatusOK || download.JSON200 == nil {
		return BoundaryEvidence{}, unexpectedStatus(http.MethodGet, path, download.StatusCode(), http.StatusOK)
	}
	if disposition := download.HTTPResponse.Header.Get("Content-Disposition"); !strings.Contains(disposition, "statement-"+job.ID+".json") {
		return BoundaryEvidence{}, fmt.Errorf("statement download did not name the job file")
	}
	document := download.JSON200
	balances, err := session.client.GetExactBalancesWithResponse(ctx, accountID, session.editor())
	if err != nil {
		return BoundaryEvidence{}, fmt.Errorf("GET /api/v2/accounts/%d/balances request failed", accountID)
	}
	if balances.StatusCode() != http.StatusOK || balances.JSON200 == nil {
		return BoundaryEvidence{}, unexpectedStatus(http.MethodGet, fmt.Sprintf("/api/v2/accounts/%d/balances", accountID), balances.StatusCode(), http.StatusOK)
	}
	if document.SchemaVersion != accounts.N2 || document.AccountId != accountID || document.Currency == "" ||
		document.Currency != balances.JSON200.Currency || document.GeneratedAt.IsZero() {
		return BoundaryEvidence{}, fmt.Errorf("period statement header did not match the account")
	}
	if !document.Period.Start.Equal(job.Start) || !document.Period.End.Equal(job.End) {
		return BoundaryEvidence{}, fmt.Errorf("period statement did not cover the requested period")
	}
	if len(document.Entries) != 2 {
		return BoundaryEvidence{}, fmt.Errorf("expected the opening and one deposit entry, got %d entries", len(document.Entries))
	}
	amounts := make([]float64, 0, 2)
	for _, entry := range document.Entries {
		amount, err := decimalValue(entry.Amount)
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if entry.PostedAt.Before(job.Start) || !entry.PostedAt.Before(job.End) {
			return BoundaryEvidence{}, fmt.Errorf("statement entry %d was posted outside the period", entry.Id)
		}
		amounts = append(amounts, amount)
	}
	first, second := document.Entries[0], document.Entries[1]
	if first.Source != "OPENING" || amounts[0] != float64(opening) ||
		second.Source != "MOVEMENT" || amounts[1] != deposit.Amount || deposit.Type != "DEPOSIT" || deposit.ToAccountID != accountID {
		return BoundaryEvidence{}, fmt.Errorf("statement entries did not match the opening balance and the ledger deposit")
	}
	history, err := a.transactionList(ctx, session.token, nil)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if len(history) != 1 || ledgerFrom(history[0]) != deposit {
		return BoundaryEvidence{}, fmt.Errorf("ledger history did not contain exactly the statement deposit")
	}
	start, err := decimalValue(document.OpeningBalance)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	end, err := decimalValue(document.ClosingBalance)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	posted, err := decimalValue(balances.JSON200.PostedBalance)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if start != 0 || end != start+amounts[0]+amounts[1] || end != posted {
		return BoundaryEvidence{}, fmt.Errorf("statement balances did not reconcile with the entries and the exact balance")
	}
	return BoundaryEvidence{"Period statement job", fmt.Sprintf("READY job whose download lists the USD %d opening entry and USD %d deposit and closes at USD %d", opening, statementDeposit, opening+statementDeposit),
		"downloaded the v2 document and matched schema, period, entries, ledger deposit and the exact posted balance"}, nil
}

// AssertForeignStatementJob checks that a second customer cannot see or use the
// first customer's job, and that the API needs a token.
func (a *Activities) AssertForeignStatementJob(ctx context.Context, other Input, accountID int64, id string) error {
	session, err := a.statementJobs(ctx, other)
	if err != nil {
		return err
	}
	jobID, err := parseJobID(id)
	if err != nil {
		return err
	}
	status, err := session.client.GetPeriodStatementWithResponse(ctx, accountID, jobID, session.editor())
	if err != nil {
		return fmt.Errorf("GET foreign statement job request failed")
	}
	if status.StatusCode() != http.StatusNotFound {
		return unexpectedStatus(http.MethodGet, "/api/v2/accounts/{accountId}/statement-jobs/{jobId}", status.StatusCode(), http.StatusNotFound)
	}
	download, err := session.client.DownloadPeriodStatementWithResponse(ctx, accountID, jobID, session.editor())
	if err != nil {
		return fmt.Errorf("GET foreign statement download request failed")
	}
	if download.StatusCode() != http.StatusNotFound || download.JSON200 != nil {
		return unexpectedStatus(http.MethodGet, "/api/v2/accounts/{accountId}/statement-jobs/{jobId}/download", download.StatusCode(), http.StatusNotFound)
	}
	now := time.Now().UTC()
	create, err := session.client.CreatePeriodStatementWithResponse(ctx, accountID,
		accounts.StatementPeriod{Start: now.Add(-time.Minute), End: now}, session.editor())
	if err != nil {
		return fmt.Errorf("POST foreign statement job request failed")
	}
	if create.StatusCode() != http.StatusNotFound {
		return unexpectedStatus(http.MethodPost, "/api/v2/accounts/{accountId}/statement-jobs", create.StatusCode(), http.StatusNotFound)
	}
	anonymous, err := session.client.GetPeriodStatementWithResponse(ctx, accountID, jobID)
	if err != nil {
		return fmt.Errorf("GET anonymous statement job request failed")
	}
	if anonymous.StatusCode() != http.StatusUnauthorized {
		return unexpectedStatus(http.MethodGet, "/api/v2/accounts/{accountId}/statement-jobs/{jobId}", anonymous.StatusCode(), http.StatusUnauthorized)
	}
	return nil
}

// ControlStatementWorker stops, starts or restarts the statement worker container.
func (a *Activities) ControlStatementWorker(ctx context.Context, action string) error {
	return controlContainer(ctx, "statement worker", a.StatementWorkerContainer, action)
}

func controlContainer(ctx context.Context, name, container, action string) error {
	switch action {
	case "stop", "start", "restart":
		if container == "" {
			return fmt.Errorf("%s container is not configured", name)
		}
		if err := exec.CommandContext(ctx, "docker", action, container).Run(); err != nil {
			return fmt.Errorf("%s %s failed", name, action)
		}
		return nil
	default:
		return fmt.Errorf("unsupported %s operation", name)
	}
}
