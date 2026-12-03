package integration

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"sort"
	"strings"
	"testing"
	"time"
)

// TestDisputesTemporalEvidence runs after the disputes Playwright journeys and the shared smoke test.
// It reads the workflows they left in the disputes Temporal server through the temporal CLI that
// the image ships (docker exec ... temporal workflow list/show) and the case rows through psql,
// then merges what it observed into the scenario report. The server is not published on the
// host, so the Go SDK cannot dial it from here.

const (
	disputeWorkflowType = "investigateDisputeV1"
	disputeQueue        = "disputes-escalation"
	disputeSignal       = "caseChangedV1"
	advanceActivityName = "advanceInvestigationV1"
	statementQueue      = "accounts-statement-exports"
)

var disputeWorkflowID = regexp.MustCompile(`^dispute-([0-9]+)$`)

// workflowFacts is what one workflow history shows.
type workflowFacts struct {
	ID               string         `json:"workflow_id"`
	Type             string         `json:"type"`
	TaskQueue        string         `json:"task_queue"`
	Status           string         `json:"status"`
	Signals          int            `json:"case_changed_signals"`
	TimersStarted    int            `json:"timers_started"`
	TimersFired      int            `json:"timers_fired"`
	Activities       map[string]int `json:"activities_scheduled"`
	WorkerIdentities []string       `json:"worker_identities"`
	CaseStatus       string         `json:"case_status,omitempty"`
}

func normalizeEventType(value string) string {
	return strings.TrimPrefix(strings.ToLower(strings.ReplaceAll(value, "_", "")), "eventtype")
}

// historyEvents returns every object with an eventType, in document order.
func historyEvents(value any) []map[string]any {
	switch typed := value.(type) {
	case []any:
		var events []map[string]any
		for _, item := range typed {
			events = append(events, historyEvents(item)...)
		}
		return events
	case map[string]any:
		if _, ok := typed["eventType"]; ok {
			return []map[string]any{typed}
		}
		keys := make([]string, 0, len(typed))
		for key := range typed {
			keys = append(keys, key)
		}
		sort.Strings(keys)
		var events []map[string]any
		for _, key := range keys {
			events = append(events, historyEvents(typed[key])...)
		}
		return events
	}
	return nil
}

// nestedName finds the first value stored under key. An object value is read through its name field.
func nestedName(value any, key string) string {
	switch typed := value.(type) {
	case []any:
		for _, item := range typed {
			if found := nestedName(item, key); found != "" {
				return found
			}
		}
	case map[string]any:
		if candidate, ok := typed[key]; ok {
			switch named := candidate.(type) {
			case string:
				return named
			case map[string]any:
				if name, ok := named["name"].(string); ok {
					return name
				}
			}
		}
		keys := make([]string, 0, len(typed))
		for name := range typed {
			keys = append(keys, name)
		}
		sort.Strings(keys)
		for _, name := range keys {
			if found := nestedName(typed[name], key); found != "" {
				return found
			}
		}
	}
	return ""
}

func decodeValues(output []byte) ([]any, error) {
	decoder := json.NewDecoder(bytes.NewReader(output))
	var values []any
	for decoder.More() {
		var value any
		if err := decoder.Decode(&value); err != nil {
			return nil, err
		}
		values = append(values, value)
	}
	return values, nil
}

// parseWorkflowIDs reads workflow IDs from `temporal workflow list --output json`, whether the
// CLI prints one array or one object per line.
func parseWorkflowIDs(output []byte) ([]string, error) {
	values, err := decodeValues(output)
	if err != nil {
		return nil, fmt.Errorf("workflow list was not JSON")
	}
	var ids []string
	var collect func(any)
	collect = func(value any) {
		switch typed := value.(type) {
		case []any:
			for _, item := range typed {
				collect(item)
			}
		case map[string]any:
			if id, ok := typed["workflowId"].(string); ok {
				if !slices.Contains(ids, id) {
					ids = append(ids, id)
				}
				return
			}
			for _, item := range typed {
				collect(item)
			}
		}
	}
	for _, value := range values {
		collect(value)
	}
	return ids, nil
}

var closedStatuses = map[string]string{
	"workflowexecutioncompleted":      "completed",
	"workflowexecutionfailed":         "failed",
	"workflowexecutiontimedout":       "timed_out",
	"workflowexecutionterminated":     "terminated",
	"workflowexecutioncanceled":       "canceled",
	"workflowexecutioncontinuedasnew": "continued_as_new",
}

// parseHistory summarises `temporal workflow show --output json` for one workflow.
func parseHistory(id string, output []byte) (workflowFacts, error) {
	values, err := decodeValues(output)
	if err != nil {
		return workflowFacts{}, fmt.Errorf("history of %s was not JSON", id)
	}
	var events []map[string]any
	for _, value := range values {
		events = append(events, historyEvents(value)...)
	}
	if len(events) == 0 {
		return workflowFacts{}, fmt.Errorf("history of %s has no events", id)
	}
	facts := workflowFacts{
		ID: id, Status: "running", Activities: make(map[string]int),
		Type:      nestedName(events[0], "workflowType"),
		TaskQueue: nestedName(events[0], "taskQueue"),
	}
	identities := make(map[string]bool)
	for _, event := range events {
		kind := normalizeEventType(fmt.Sprint(event["eventType"]))
		switch kind {
		case "workflowexecutionsignaled":
			if nestedName(event, "signalName") == disputeSignal {
				facts.Signals++
			}
		case "timerstarted":
			facts.TimersStarted++
		case "timerfired":
			facts.TimersFired++
		case "activitytaskscheduled":
			facts.Activities[nestedName(event, "activityType")]++
		case "workflowtaskstarted", "workflowtaskcompleted":
			if identity := nestedName(event, "identity"); identity != "" {
				identities[identity] = true
			}
		}
		if status, closed := closedStatuses[kind]; closed && status != "" {
			facts.Status = status
		}
	}
	for identity := range identities {
		facts.WorkerIdentities = append(facts.WorkerIdentities, identity)
	}
	sort.Strings(facts.WorkerIdentities)
	return facts, nil
}

// parseCaseStatuses reads `SELECT id, status FROM disputes.cases` rows printed by psql -At.
func parseCaseStatuses(output []byte) map[string]string {
	statuses := make(map[string]string)
	for _, line := range strings.Split(strings.TrimSpace(string(output)), "\n") {
		if id, status, found := strings.Cut(strings.TrimSpace(line), "|"); found {
			statuses[id] = status
		}
	}
	return statuses
}

// evaluateDisputeEvidence checks the dispute workflows and returns the ones it accepted.
func evaluateDisputeEvidence(workflows []workflowFacts, cases map[string]string) ([]workflowFacts, error) {
	var disputes []workflowFacts
	for _, facts := range workflows {
		match := disputeWorkflowID.FindStringSubmatch(facts.ID)
		if match == nil || facts.Type != disputeWorkflowType {
			continue
		}
		facts.CaseStatus = cases[match[1]]
		disputes = append(disputes, facts)
	}
	completed, running := 0, 0
	for _, facts := range disputes {
		if facts.TaskQueue != disputeQueue {
			return nil, fmt.Errorf("%s ran on task queue %q, expected %s", facts.ID, facts.TaskQueue, disputeQueue)
		}
		switch facts.Status {
		case "running":
			running++
			if facts.CaseStatus != "OPEN" && facts.CaseStatus != "ESCALATED" {
				return nil, fmt.Errorf("%s is still running but case status is %q", facts.ID, facts.CaseStatus)
			}
		case "completed":
			completed++
			// The browser journey escalates the case through the durable timer after the worker
			// is replaced, answers evidence, and resolves it; each case change signals the workflow.
			switch {
			case facts.CaseStatus != "RESOLVED":
				return nil, fmt.Errorf("%s completed but case status is %q, expected RESOLVED", facts.ID, facts.CaseStatus)
			case facts.Signals < 1:
				return nil, fmt.Errorf("%s completed without a %s signal", facts.ID, disputeSignal)
			case facts.TimersStarted < 1 || facts.TimersFired < 1:
				return nil, fmt.Errorf("%s has %d timers started and %d fired, expected the escalation timer to fire", facts.ID, facts.TimersStarted, facts.TimersFired)
			case facts.Activities[advanceActivityName] < 2:
				return nil, fmt.Errorf("%s ran %d %s activities, expected at least 2", facts.ID, facts.Activities[advanceActivityName], advanceActivityName)
			case len(facts.WorkerIdentities) < 2:
				return nil, fmt.Errorf("%s was served by %d worker identities, expected the replacement worker to continue it", facts.ID, len(facts.WorkerIdentities))
			}
		default:
			return nil, fmt.Errorf("%s ended as %s, expected running or completed", facts.ID, facts.Status)
		}
	}
	// One case is resolved in the browser journey; the shared smoke test files a second that stays open.
	if completed != 1 || running < 1 {
		return nil, fmt.Errorf("found %d completed and %d running %s workflows, expected 1 completed (browser journey) and at least 1 running (smoke test)", completed, running, disputeWorkflowType)
	}
	return disputes, nil
}

// evaluateStatementEvidence checks the statement-export workflows of the browser and smoke journeys.
func evaluateStatementEvidence(workflows []workflowFacts) ([]workflowFacts, error) {
	var statements []workflowFacts
	completed := 0
	for _, facts := range workflows {
		if !strings.HasPrefix(facts.ID, "statement-") {
			continue
		}
		statements = append(statements, facts)
		if facts.TaskQueue != statementQueue {
			return nil, fmt.Errorf("%s ran on task queue %q, expected %s", facts.ID, facts.TaskQueue, statementQueue)
		}
		switch facts.Status {
		case "running":
		case "completed":
			completed++
			if facts.TimersStarted < 1 || facts.TimersFired < 1 {
				return nil, fmt.Errorf("%s completed without its expiry timer firing", facts.ID)
			}
		default:
			return nil, fmt.Errorf("%s ended as %s, expected running or completed", facts.ID, facts.Status)
		}
	}
	// The browser journey waits for its export to expire, which completes the workflow.
	if completed < 1 {
		return nil, fmt.Errorf("found %d statement workflows and none completed after expiry", len(statements))
	}
	return statements, nil
}

func dockerOutput(ctx context.Context, container string, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	output, err := exec.CommandContext(ctx, "docker", append([]string{"exec", container}, args...)...).Output()
	if err != nil {
		return nil, fmt.Errorf("%s probe failed", args[0])
	}
	return output, nil
}

func collectWorkflows(ctx context.Context, temporal string) ([]workflowFacts, error) {
	list, err := dockerOutput(ctx, temporal, "temporal", "workflow", "list", "--output", "json")
	if err != nil {
		return nil, err
	}
	ids, err := parseWorkflowIDs(list)
	if err != nil {
		return nil, err
	}
	var workflows []workflowFacts
	for _, id := range ids {
		if !strings.HasPrefix(id, "dispute-") && !strings.HasPrefix(id, "statement-") {
			continue
		}
		history, err := dockerOutput(ctx, temporal, "temporal", "workflow", "show", "--workflow-id", id, "--output", "json")
		if err != nil {
			return nil, err
		}
		facts, err := parseHistory(id, history)
		if err != nil {
			return nil, err
		}
		workflows = append(workflows, facts)
	}
	return workflows, nil
}

func writeScenarioReport(path string, update func(map[string]any)) error {
	report := map[string]any{}
	if data, err := os.ReadFile(path); err == nil {
		_ = json.Unmarshal(data, &report)
	}
	update(report)
	data, err := json.MarshalIndent(report, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(path, append(data, '\n'), 0600)
}

func TestDisputesTemporalEvidence(t *testing.T) {
	temporal, postgres, report := os.Getenv("MICROSVC_DISPUTES_TEMPORAL_CONTAINER"), os.Getenv("MICROSVC_POSTGRES_CONTAINER"), os.Getenv("MICROSVC_REPORT")
	if temporal == "" || postgres == "" || report == "" {
		t.Skip("run the disputes Compose scenario")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	var disputes, statements []workflowFacts
	var failure error
	t.Cleanup(func() {
		err := writeScenarioReport(report, func(data map[string]any) {
			data["workflow_passed"] = failure == nil && !t.Failed()
			data["workflow_stage"] = "temporal_evidence"
			data["temporal_evidence"] = map[string]any{
				"dispute_workflows":   disputes,
				"statement_workflows": statements,
			}
			if failure != nil {
				data["temporal_error"] = failure.Error()
			}
		})
		if err != nil {
			t.Error(err)
		}
	})
	// Workflow completion trails the last browser action by the signal dispatcher and the
	// statement retention window, so poll until the facts hold or the deadline passes.
	deadline := time.Now().Add(100 * time.Second)
	for {
		failure = func() error {
			workflows, err := collectWorkflows(ctx, temporal)
			if err != nil {
				return err
			}
			rows, err := dockerOutput(ctx, postgres, "psql", "-Atq", "-U", "postgres", "-d", "banking_app",
				"-c", "SELECT id, status FROM disputes.cases ORDER BY id")
			if err != nil {
				return err
			}
			if disputes, err = evaluateDisputeEvidence(workflows, parseCaseStatuses(rows)); err != nil {
				return err
			}
			statements, err = evaluateStatementEvidence(workflows)
			return err
		}()
		if failure == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal(failure)
		}
		time.Sleep(3 * time.Second)
	}
	for _, facts := range append(append([]workflowFacts{}, disputes...), statements...) {
		t.Logf("%s (%s) %s on %s: %d signals, %d/%d timers fired, %d workers", facts.ID, facts.Type, facts.Status,
			facts.TaskQueue, facts.Signals, facts.TimersFired, facts.TimersStarted, len(facts.WorkerIdentities))
	}
}

func historyJSON(types []string, firstQueue, firstType string, identities []string) []byte {
	events := []map[string]any{{
		"eventId": "1", "eventType": types[0],
		"workflowExecutionStartedEventAttributes": map[string]any{
			"workflowType": map[string]any{"name": firstType}, "taskQueue": map[string]any{"name": firstQueue},
		},
	}}
	started := 0
	for index, kind := range types[1:] {
		event := map[string]any{"eventId": fmt.Sprint(index + 2), "eventType": kind}
		switch normalizeEventType(kind) {
		case "workflowexecutionsignaled":
			event["workflowExecutionSignaledEventAttributes"] = map[string]any{"signalName": disputeSignal}
		case "activitytaskscheduled":
			event["activityTaskScheduledEventAttributes"] = map[string]any{"activityType": map[string]any{"name": advanceActivityName}}
		case "workflowtaskstarted":
			event["workflowTaskStartedEventAttributes"] = map[string]any{"identity": identities[started%len(identities)]}
			started++
		}
		events = append(events, event)
	}
	data, _ := json.Marshal(map[string]any{"events": events})
	return data
}

func TestParseHistoryAndEvaluate(t *testing.T) {
	for name, style := range map[string]func(string) string{
		"proto enum names": func(kind string) string { return "EVENT_TYPE_" + kind },
		"camel case names": func(kind string) string {
			var out strings.Builder
			for _, word := range strings.Split(kind, "_") {
				out.WriteString(word[:1] + strings.ToLower(word[1:]))
			}
			return out.String()
		},
	} {
		t.Run(name, func(t *testing.T) {
			kinds := func(names ...string) []string {
				converted := make([]string, len(names))
				for index, kind := range names {
					converted[index] = style(kind)
				}
				return converted
			}
			completedKinds := kinds("WORKFLOW_EXECUTION_STARTED", "WORKFLOW_TASK_STARTED", "ACTIVITY_TASK_SCHEDULED", "TIMER_STARTED",
				"WORKFLOW_EXECUTION_SIGNALED", "WORKFLOW_TASK_STARTED", "TIMER_FIRED", "ACTIVITY_TASK_SCHEDULED",
				"WORKFLOW_EXECUTION_SIGNALED", "ACTIVITY_TASK_SCHEDULED", "WORKFLOW_EXECUTION_COMPLETED")
			openKinds := kinds("WORKFLOW_EXECUTION_STARTED", "WORKFLOW_TASK_STARTED", "ACTIVITY_TASK_SCHEDULED", "TIMER_STARTED")
			done, err := parseHistory("dispute-7", historyJSON(completedKinds, disputeQueue, disputeWorkflowType, []string{"1@old@", "1@new@"}))
			if err != nil {
				t.Fatal(err)
			}
			open, err := parseHistory("dispute-8", historyJSON(openKinds, disputeQueue, disputeWorkflowType, []string{"1@old@"}))
			if err != nil {
				t.Fatal(err)
			}
			statement, err := parseHistory("statement-3", historyJSON(kinds("WORKFLOW_EXECUTION_STARTED", "TIMER_STARTED", "TIMER_FIRED", "WORKFLOW_EXECUTION_COMPLETED"),
				statementQueue, "StatementExport", []string{"x"}))
			if err != nil {
				t.Fatal(err)
			}
			if done.Status != "completed" || done.Signals != 2 || done.TimersFired != 1 || done.Activities[advanceActivityName] != 3 ||
				len(done.WorkerIdentities) != 2 || done.Type != disputeWorkflowType || done.TaskQueue != disputeQueue || open.Status != "running" {
				t.Fatalf("unexpected facts %+v / %+v", done, open)
			}
			workflows := []workflowFacts{done, open, statement}
			cases := map[string]string{"7": "RESOLVED", "8": "OPEN"}
			if _, err := evaluateDisputeEvidence(workflows, cases); err != nil {
				t.Fatal(err)
			}
			if _, err := evaluateStatementEvidence(workflows); err != nil {
				t.Fatal(err)
			}
			if _, err := evaluateDisputeEvidence(workflows, map[string]string{"7": "ESCALATED", "8": "OPEN"}); err == nil {
				t.Error("a completed workflow with an unresolved case was accepted")
			}
			if _, err := evaluateDisputeEvidence([]workflowFacts{open}, map[string]string{"8": "OPEN"}); err == nil {
				t.Error("evidence without a completed dispute was accepted")
			}
			failed := open
			failed.Status = "failed"
			if _, err := evaluateDisputeEvidence([]workflowFacts{done, failed}, cases); err == nil {
				t.Error("a failed dispute workflow was accepted")
			}
			sameWorker := done
			sameWorker.WorkerIdentities = []string{"1@old@"}
			if _, err := evaluateDisputeEvidence([]workflowFacts{sameWorker, open}, cases); err == nil {
				t.Error("a dispute served by one worker identity was accepted")
			}
			if _, err := evaluateStatementEvidence([]workflowFacts{{ID: "statement-9", Status: "running", TaskQueue: statementQueue}}); err == nil {
				t.Error("statement evidence without a completed workflow was accepted")
			}
		})
	}
}

func TestParseWorkflowIDs(t *testing.T) {
	array := `[{"execution":{"workflowId":"dispute-1","runId":"a"},"status":"Completed"},{"execution":{"workflowId":"statement-2","runId":"b"}}]`
	lines := `{"execution":{"workflowId":"dispute-1"}}` + "\n" + `{"execution":{"workflowId":"dispute-3"}}` + "\n"
	for output, want := range map[string][]string{array: {"dispute-1", "statement-2"}, lines: {"dispute-1", "dispute-3"}} {
		got, err := parseWorkflowIDs([]byte(output))
		if err != nil || !slices.Equal(got, want) {
			t.Errorf("parseWorkflowIDs(%q) = %v, %v; want %v", output, got, err, want)
		}
	}
	if _, err := parseWorkflowIDs([]byte("not json")); err == nil {
		t.Error("non-JSON output was accepted")
	}
	if got := parseCaseStatuses([]byte("1|RESOLVED\n2|OPEN\n")); got["1"] != "RESOLVED" || got["2"] != "OPEN" {
		t.Errorf("unexpected case statuses %v", got)
	}
}
