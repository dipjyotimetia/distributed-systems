package workflow

import (
	"context"
	"errors"
	"testing"

	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	sdk "go.temporal.io/sdk/client"
)

type fakeStarter struct {
	err     error
	options sdk.StartWorkflowOptions
}

func (f *fakeStarter) ExecuteWorkflow(_ context.Context, options sdk.StartWorkflowOptions, _ interface{}, _ ...interface{}) (sdk.WorkflowRun, error) {
	f.options = options
	return nil, f.err
}

func TestStartUsesCaseIDAndRejectsDuplicates(t *testing.T) {
	starter := &fakeStarter{}
	if err := Start(context.Background(), starter, "case-1"); err != nil {
		t.Fatal(err)
	}
	if starter.options.ID != "case-1" || starter.options.TaskQueue != TaskQueue ||
		starter.options.WorkflowIDReusePolicy != enumspb.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE {
		t.Fatalf("unexpected options %+v", starter.options)
	}
}

func TestStartTreatsAlreadyStartedAsSuccess(t *testing.T) {
	starter := &fakeStarter{err: serviceerror.NewWorkflowExecutionAlreadyStarted("exists", "", "")}
	if err := Start(context.Background(), starter, "case-1"); err != nil {
		t.Fatal(err)
	}
}

func TestStartReturnsOtherErrors(t *testing.T) {
	starter := &fakeStarter{err: errors.New("temporal unavailable")}
	if err := Start(context.Background(), starter, "case-1"); err == nil {
		t.Fatal("expected error")
	}
}
