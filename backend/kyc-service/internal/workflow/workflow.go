package workflow

import (
	"context"
	"errors"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/screen"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/store"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"
)

// ReviewWorkflow is the workflow type the worker registers: the Go function name of Review (the
// worker calls RegisterWorkflow(Review) without a name). Earlier docs called it "reviewKycV1", but
// histories are recorded as "Review"; renaming the registration would orphan running reviews.
const ReviewWorkflow = "Review"
const DecisionSignal = "kycDecisionV1"

type Input struct{ CaseID string }

type Activities struct{ Store *store.Store }

func Review(ctx workflow.Context, in Input) error {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{StartToCloseTimeout: 10 * time.Second})
	var reference string
	if err := workflow.ExecuteActivity(ctx, "LoadReference", in.CaseID).Get(ctx, &reference); err != nil {
		return err
	}
	var decided *bool
	if err := workflow.ExecuteActivity(ctx, "PendingDecision", in.CaseID).Get(ctx, &decided); err != nil {
		return err
	}
	var status string
	// Screening is an activity: a screener is I/O (and may change), which workflow code must not do.
	// Histories recorded before this change screened inline and have no Screen activity.
	if workflow.GetVersion(ctx, "kyc-screen-activity", workflow.DefaultVersion, 1) == workflow.DefaultVersion {
		status = screen.Outcome(reference)
	} else if decided == nil {
		if err := workflow.ExecuteActivity(ctx, "Screen", reference).Get(ctx, &status); err != nil {
			return err
		}
	}
	if decided != nil {
		status = statusFrom(*decided)
	} else if status == "REVIEW" {
		approve, err := awaitDecision(ctx, in.CaseID)
		if err != nil {
			return err
		}
		status = statusFrom(approve)
	}
	return workflow.ExecuteActivity(ctx, "Complete", in.CaseID, status).Get(ctx, nil)
}

// DecisionRecheckInterval bounds how long a review waits on a lost signal.
// The decision is committed in PostgreSQL before the signal is sent, so the
// workflow periodically reloads it instead of relying on signal delivery alone.
const DecisionRecheckInterval = time.Minute

func awaitDecision(ctx workflow.Context, caseID string) (bool, error) {
	signals := workflow.GetSignalChannel(ctx, DecisionSignal)
	var approve bool
	// Histories recorded before the recheck loop keep the original blocking receive.
	if workflow.GetVersion(ctx, "kyc-decision-recheck", workflow.DefaultVersion, 1) == workflow.DefaultVersion {
		signals.Receive(ctx, &approve)
		return approve, nil
	}
	for {
		received := false
		timerCtx, cancel := workflow.WithCancel(ctx)
		selector := workflow.NewSelector(ctx)
		selector.AddReceive(signals, func(c workflow.ReceiveChannel, _ bool) {
			c.Receive(ctx, &approve)
			received = true
		})
		selector.AddFuture(workflow.NewTimer(timerCtx, DecisionRecheckInterval), func(workflow.Future) {})
		selector.Select(ctx)
		cancel()
		if received {
			return approve, nil
		}
		var decided *bool
		if err := workflow.ExecuteActivity(ctx, "PendingDecision", caseID).Get(ctx, &decided); err != nil {
			return false, err
		}
		if decided != nil {
			return *decided, nil
		}
	}
}

func statusFrom(approve bool) string {
	if approve {
		return "APPROVED"
	}
	return "REJECTED"
}

// LoadReference returns the reference the workflow screens. A high-risk
// reference that the legacy Outcome function would approve is reported
// as "REVIEW", so automation never approves it: the decision comes from an
// activity result, which keeps the workflow deterministic.
func (a *Activities) LoadReference(ctx context.Context, id string) (string, error) {
	reference, err := a.Store.Reference(ctx, id)
	if err != nil {
		return "", err
	}
	if a.Store.FourEyes.HighRisk(reference) && screen.Outcome(reference) == "APPROVED" {
		return "REVIEW", nil
	}
	return reference, nil
}

// Screen returns the screening outcome of a document reference. New executions use
// Assess. Outcome stays available for histories that screened inline.
func (a *Activities) Screen(_ context.Context, reference string) (string, error) {
	return screen.Assess(reference), nil
}

func (a *Activities) PendingDecision(ctx context.Context, id string) (*bool, error) {
	return a.Store.Decision(ctx, id)
}

func (a *Activities) Complete(ctx context.Context, id, status string) error {
	err := a.Store.Complete(ctx, id, status)
	if errors.Is(err, store.ErrApprovalRequired) {
		// Retrying cannot help: an operator has to decide the case.
		return temporal.NewNonRetryableApplicationError(err.Error(), "ApprovalRequired", err)
	}
	return err
}
