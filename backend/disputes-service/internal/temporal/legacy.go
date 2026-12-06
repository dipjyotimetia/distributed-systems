package temporal

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"time"

	disputesv1 "github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/generated/disputes/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/disputes-service/internal/postgres"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/trace"
	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/api/serviceerror"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/contrib/opentelemetry"
	"go.temporal.io/sdk/interceptor"
	"go.temporal.io/sdk/worker"
	"go.temporal.io/sdk/workflow"
)

const TaskQueue = "disputes-escalation"

type Escalation struct {
	CaseID   int64
	Deadline time.Time
}

func escalateDispute(ctx workflow.Context, input Escalation) error {
	if delay := input.Deadline.Sub(workflow.Now(ctx)); delay > 0 {
		if err := workflow.Sleep(ctx, delay); err != nil {
			return err
		}
	}
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{StartToCloseTimeout: 10 * time.Second})
	return workflow.ExecuteActivity(ctx, "escalate", input.CaseID).Get(ctx, nil)
}

type WorkflowStarter interface {
	ExecuteWorkflow(context.Context, client.StartWorkflowOptions, interface{}, ...interface{}) (client.WorkflowRun, error)
}

func startDispute(ctx context.Context, temporal WorkflowStarter, input Escalation, modern bool) error {
	name := "escalateDispute"
	var payload any = input
	if modern {
		name = investigationWorkflow
		payload = &disputesv1.CaseRevision{CaseId: input.CaseID}
	}
	_, err := temporal.ExecuteWorkflow(ctx, client.StartWorkflowOptions{
		ID:                                       fmt.Sprintf("dispute-%d", input.CaseID),
		TaskQueue:                                TaskQueue,
		WorkflowIDReusePolicy:                    enumspb.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE,
		WorkflowExecutionErrorWhenAlreadyStarted: true,
	}, name, payload)
	var alreadyStarted *serviceerror.WorkflowExecutionAlreadyStarted
	if errors.As(err, &alreadyStarted) {
		return nil
	}
	return err
}

// dispatchOne starts a case's workflow as a child of the request that opened the case
// (traceParent from the outbox row), so the workflow and its activities join that trace.
func dispatchOne(ctx context.Context, temporal WorkflowStarter, input Escalation, modern bool, traceParent string) error {
	parent := ctx
	if traceParent != "" {
		parent = propagation.TraceContext{}.Extract(ctx, propagation.MapCarrier{"traceparent": traceParent})
	}
	spanCtx, span := otel.Tracer("disputes").Start(parent, "disputes.outbox dispatch",
		trace.WithSpanKind(trace.SpanKindProducer), trace.WithAttributes(attribute.Int64("dispute.case_id", input.CaseID)))
	defer span.End()
	startCtx, cancel := context.WithTimeout(spanCtx, 5*time.Second)
	defer cancel()
	err := startDispute(startCtx, temporal, input, modern)
	if err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, err.Error())
	}
	return err
}

func Dispatch(ctx context.Context, db *sql.DB, temporal WorkflowStarter) error {
	rows, err := db.QueryContext(ctx, `SELECT case_id, deadline, escalation_deadline IS NOT NULL, coalesce(trace_parent, '')
 FROM disputes.workflow_outbox JOIN disputes.cases ON id=case_id ORDER BY case_id LIMIT 100`)
	if err != nil {
		return err
	}
	defer rows.Close()
	type pending struct {
		Escalation
		modern      bool
		traceParent string
	}
	var batch []pending
	for rows.Next() {
		var input pending
		if err := rows.Scan(&input.CaseID, &input.Deadline, &input.modern, &input.traceParent); err != nil {
			return err
		}
		batch = append(batch, input)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	// One failing row must not hold back the rest of the batch: log it, keep its outbox row for the
	// next pass, and carry on.
	var failures []error
	for _, input := range batch {
		if ctx.Err() != nil {
			return errors.Join(append(failures, ctx.Err())...)
		}
		if err := dispatchOne(ctx, temporal, input.Escalation, input.modern, input.traceParent); err != nil {
			slog.Warn("Dispute workflow start failed; will retry", "case_id", input.CaseID, "error", err)
			failures = append(failures, fmt.Errorf("case %d: %w", input.CaseID, err))
			continue
		}
		if _, err := db.ExecContext(ctx, "DELETE FROM disputes.workflow_outbox WHERE case_id=$1", input.CaseID); err != nil {
			slog.Warn("Dispute workflow outbox delete failed; will retry", "case_id", input.CaseID, "error", err)
			failures = append(failures, fmt.Errorf("case %d: %w", input.CaseID, err))
		}
	}
	return errors.Join(failures...)
}
func Run(ctx context.Context, db *sql.DB, s *postgres.Store, serve func(context.Context, *http.ServeMux) error) error {
	tracing, err := opentelemetry.NewTracingInterceptor(opentelemetry.TracerOptions{})
	if err != nil {
		return err
	}
	// On the client the interceptor propagates context into ExecuteWorkflow/SignalWorkflow
	// (outbox dispatch, the AI research start) and, being a WorkerInterceptor too, it is
	// applied to this worker's workflows and activities.
	temporal, err := client.NewLazyClient(client.Options{
		HostPort:     os.Getenv("TEMPORAL_ADDRESS"),
		Interceptors: []interceptor.ClientInterceptor{tracing},
	})
	if err != nil {
		return err
	}
	defer temporal.Close()
	w := worker.New(temporal, TaskQueue, worker.Options{})
	w.RegisterWorkflowWithOptions(escalateDispute, workflow.RegisterOptions{Name: "escalateDispute"})
	w.RegisterWorkflowWithOptions(investigateDispute, workflow.RegisterOptions{Name: investigationWorkflow})
	w.RegisterActivityWithOptions(func(ctx context.Context, input *disputesv1.CaseRevision) (*disputesv1.InvestigationState, error) {
		return advanceWithAI(ctx, s, temporal, input)
	}, activity.RegisterOptions{Name: advanceActivity})
	w.RegisterActivityWithOptions(func(ctx context.Context, id int64) error {
		ctx, span := otel.Tracer("disputes").Start(ctx, "disputes.escalate")
		defer span.End()
		err := s.Escalate(ctx, id)
		if err != nil {
			span.RecordError(err)
		}
		return err
	}, activity.RegisterOptions{Name: "escalate"})
	if err := w.Start(); err != nil {
		return err
	}
	defer w.Stop()
	health := http.NewServeMux()
	health.HandleFunc("GET /api/v1/health", func(w http.ResponseWriter, r *http.Request) {
		probe, cancel := context.WithTimeout(r.Context(), time.Second)
		defer cancel()
		if err := db.PingContext(probe); err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		if _, err := temporal.CheckHealth(probe, &client.CheckHealthRequest{}); err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	healthCtx, stopHealth := context.WithCancel(ctx)
	defer stopHealth()
	healthDone := make(chan error, 1)
	go func() { healthDone <- serve(healthCtx, health) }()
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		if err := Dispatch(ctx, db, temporal); err != nil && ctx.Err() == nil {
			slog.Warn("Dispute workflow dispatch will retry", "error", err)
		}
		if err := dispatchSignals(ctx, db, temporal); err != nil && ctx.Err() == nil {
			slog.Warn("Dispute signal dispatch will retry", "error", err)
		}
		select {
		case <-ctx.Done():
			return <-healthDone
		case err := <-healthDone:
			return err
		case <-ticker.C:
		}
	}
}
