package workflow

import (
	"context"
	"errors"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	sdk "go.temporal.io/sdk/client"
)

const TaskQueue = "kyc-review"

// Starter is the part of the Temporal client used to start reviews.
type Starter interface {
	ExecuteWorkflow(ctx context.Context, options sdk.StartWorkflowOptions, workflow interface{}, args ...interface{}) (sdk.WorkflowRun, error)
}

// Start launches the review for a case. A review that already exists for the
// case counts as started, so retrying an outbox row is safe.
func Start(ctx context.Context, starter Starter, caseID string) error {
	_, err := starter.ExecuteWorkflow(ctx, sdk.StartWorkflowOptions{
		ID:                                       caseID,
		TaskQueue:                                TaskQueue,
		WorkflowIDReusePolicy:                    enumspb.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE,
		WorkflowExecutionErrorWhenAlreadyStarted: true,
	}, Review, Input{CaseID: caseID})
	var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
	if errors.As(err, &alreadyStarted) {
		return nil
	}
	return err
}
