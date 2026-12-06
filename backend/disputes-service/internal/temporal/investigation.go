package temporal

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log/slog"
	"time"

	disputesv1 "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/generated/disputes/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/postgres"
	"go.opentelemetry.io/otel"
	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/workflow"
)

const investigationWorkflow = "investigateDisputeV1"
const advanceActivity = "advanceInvestigationV1"
const changedSignal = "caseChangedV1"
const aiBankingQueue = "ai-banking"
const disputeResearchWorkflow = "disputeResearchV1"

// investigationIterationsPerRun bounds the history of one investigation run: after this many
// advance/wait iterations (or when the server suggests it) the workflow continues as new with the
// latest case revision. All other state is reloaded by the advance activity.
const investigationIterationsPerRun = 200

// continueAsNewChange guards the ContinueAsNew behaviour; histories recorded before it never continue.
const continueAsNewChange = "investigation-continue-as-new"

func investigateDispute(ctx workflow.Context, input *disputesv1.CaseRevision) error {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{StartToCloseTimeout: 10 * time.Second})
	changed := workflow.GetSignalChannel(ctx, changedSignal)
	canContinue := workflow.GetVersion(ctx, continueAsNewChange, workflow.DefaultVersion, 1) == 1
	for iteration := 1; ; iteration++ {
		if canContinue && (iteration > investigationIterationsPerRun || (iteration > 1 && workflow.GetInfo(ctx).GetContinueAsNewSuggested())) {
			// Fold signals that already arrived into the carried revision: they are not carried over.
			for {
				var revision disputesv1.CaseRevision
				if !changed.ReceiveAsync(&revision) {
					break
				}
				if revision.GetRevision() > input.GetRevision() {
					input = &revision
				}
			}
			return workflow.NewContinueAsNewError(ctx, investigationWorkflow, input)
		}
		var state disputesv1.InvestigationState
		if err := workflow.ExecuteActivity(ctx, advanceActivity, input).Get(ctx, &state); err != nil {
			return err
		}
		if state.GetResolved() {
			return nil
		}
		selector := workflow.NewSelector(ctx)
		selector.AddReceive(changed, func(channel workflow.ReceiveChannel, _ bool) {
			var revision disputesv1.CaseRevision
			channel.Receive(ctx, &revision)
			if revision.GetRevision() > input.GetRevision() {
				input = &revision
			}
		})
		timerCtx, cancel := workflow.WithCancel(ctx)
		if deadline := state.GetNextDeadlineEpochMillis(); deadline != 0 {
			delay := time.UnixMilli(deadline).Sub(workflow.Now(ctx))
			selector.AddFuture(workflow.NewTimer(timerCtx, delay), func(workflow.Future) {})
		}
		selector.Select(ctx)
		cancel()
		if err := ctx.Err(); err != nil {
			return err
		}
	}
}

func advance(ctx context.Context, store *postgres.Store, input *disputesv1.CaseRevision) (*disputesv1.InvestigationState, error) {
	return advanceWithAI(ctx, store, nil, input)
}

func advanceWithAI(ctx context.Context, store *postgres.Store, temporal WorkflowStarter, input *disputesv1.CaseRevision) (*disputesv1.InvestigationState, error) {
	ctx, span := otel.Tracer("disputes").Start(ctx, "disputes.advanceInvestigation")
	defer span.End()
	resolved, deadline, err := store.Advance(ctx, input.GetCaseId())
	if err != nil {
		span.RecordError(err)
		return nil, err
	}
	if !resolved && temporal != nil {
		if err := maybeStartAiResearch(ctx, store, temporal, input.GetCaseId()); err != nil {
			// Research is best-effort; investigation continues without blocking money paths.
			span.RecordError(err)
		}
	}
	state := &disputesv1.InvestigationState{Resolved: resolved}
	if deadline != nil {
		state.NextDeadlineEpochMillis = deadline.Add(time.Millisecond - time.Nanosecond).UnixMilli()
	}
	return state, nil
}

// disputeResearchInput matches the Python DisputeResearchInput JSON field names.
type disputeResearchInput struct {
	CaseID int64  `json:"case_id"`
	Locale string `json:"locale"`
}

func maybeStartAiResearch(ctx context.Context, store *postgres.Store, temporal WorkflowStarter, caseID int64) error {
	needed, err := store.NeedsAiDraft(ctx, caseID)
	if err != nil || !needed {
		return err
	}
	// ALLOW_DUPLICATE_FAILED_ONLY so a crashed/failed research run can be retried
	// when NeedsAiDraft is still true; a successful completed run is not restarted.
	_, err = temporal.ExecuteWorkflow(ctx, client.StartWorkflowOptions{
		ID:                                       fmt.Sprintf("dispute-ai-%d", caseID),
		TaskQueue:                                aiBankingQueue,
		WorkflowIDReusePolicy:                    enumspb.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY,
		WorkflowExecutionErrorWhenAlreadyStarted: true,
	}, disputeResearchWorkflow, disputeResearchInput{
		CaseID: caseID,
		Locale: "en-US",
	})
	var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
	if errors.As(err, &alreadyStarted) {
		return nil
	}
	return err
}

type signalClient interface {
	SignalWorkflow(context.Context, string, string, string, interface{}) error
}

func dispatchSignals(ctx context.Context, db *sql.DB, temporal signalClient) error {
	rows, err := db.QueryContext(ctx, `SELECT case_id, revision FROM disputes.signal_outbox s
		WHERE NOT EXISTS (SELECT FROM disputes.workflow_outbox w WHERE w.case_id=s.case_id)
		ORDER BY case_id LIMIT 100`)
	if err != nil {
		return err
	}
	batch := []*disputesv1.CaseRevision{}
	for rows.Next() {
		input := new(disputesv1.CaseRevision)
		if err := rows.Scan(&input.CaseId, &input.Revision); err != nil {
			rows.Close()
			return err
		}
		batch = append(batch, input)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}
	// As in Dispatch, a failing row is logged and retried on the next pass without blocking the rest.
	var failures []error
	for _, input := range batch {
		if ctx.Err() != nil {
			return errors.Join(append(failures, ctx.Err())...)
		}
		call, cancel := context.WithTimeout(ctx, 5*time.Second)
		err := temporal.SignalWorkflow(call, fmt.Sprintf("dispute-%d", input.GetCaseId()), "", changedSignal, input)
		cancel()
		var closed *serviceerror.NotFound
		if err != nil && !errors.As(err, &closed) {
			slog.Warn("Dispute signal failed; will retry", "case_id", input.GetCaseId(), "error", err)
			failures = append(failures, fmt.Errorf("case %d: %w", input.GetCaseId(), err))
			continue
		}
		if _, err := db.ExecContext(ctx, "DELETE FROM disputes.signal_outbox WHERE case_id=$1 AND revision=$2", input.GetCaseId(), input.GetRevision()); err != nil {
			slog.Warn("Dispute signal outbox delete failed; will retry", "case_id", input.GetCaseId(), "error", err)
			failures = append(failures, fmt.Errorf("case %d: %w", input.GetCaseId(), err))
		}
	}
	return errors.Join(failures...)
}
