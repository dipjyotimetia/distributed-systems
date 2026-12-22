package workflow

import (
	"path/filepath"
	"testing"

	"go.temporal.io/sdk/worker"
	sdk "go.temporal.io/sdk/workflow"
)

// The histories were recorded from a real Temporal server with synthetic cases. Reviews can wait
// for an operator for days, so a deploy must be able to continue the ones already running. If this
// fails, put the workflow change behind workflow.GetVersion; do not re-record the histories.
//
//   - review-inline-screening: before the Screen activity, approved by an operator after a recheck
//   - review-auto-approved and review-operator-approved: the workflow as of 2026-12-22
func TestReplayRecordedReviews(t *testing.T) {
	histories, err := filepath.Glob("testdata/*.json")
	if err != nil || len(histories) != 3 {
		t.Fatalf("found %d recorded histories, want 3: %v", len(histories), err)
	}
	for _, history := range histories {
		t.Run(filepath.Base(history), func(t *testing.T) {
			replayer := worker.NewWorkflowReplayer()
			replayer.RegisterWorkflowWithOptions(Review, sdk.RegisterOptions{Name: ReviewWorkflow})
			if err := replayer.ReplayWorkflowHistoryFromJSONFile(nil, history); err != nil {
				t.Fatal(err)
			}
		})
	}
}
