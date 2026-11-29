package integration

import (
	"context"
	"errors"
	"fmt"
	"time"

	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"
)

// pollOptions gives a bounded polling activity one attempt and enough time to
// exhaust its own limit, so a stuck dependency fails the scenario instead of
// being retried silently.
func pollOptions(limit time.Duration) workflow.ActivityOptions {
	return workflow.ActivityOptions{
		StartToCloseTimeout: limit + 15*time.Second,
		RetryPolicy:         &temporal.RetryPolicy{MaximumAttempts: 1},
	}
}

type stopPolling struct{ error }

func (e stopPolling) Unwrap() error { return e.error }

// permanent marks a probe error that must end polling immediately.
func permanent(err error) error { return stopPolling{err} }

// pollUntil calls probe once per interval until it reports done, returns a
// permanent error, the limit passes or ctx ends. Other probe errors are
// transient and only reported if the limit passes.
func pollUntil(ctx context.Context, limit, interval time.Duration, probe func(context.Context) (bool, error)) error {
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	var last error
	for {
		done, err := probe(ctx)
		var stop stopPolling
		switch {
		case errors.As(err, &stop):
			return stop.error
		case err == nil && done:
			return nil
		case err != nil:
			last = err
		}
		select {
		case <-ctx.Done():
			if last == nil {
				return fmt.Errorf("condition not met within %s", limit)
			}
			return fmt.Errorf("condition not met within %s: %w", limit, last)
		case <-ticker.C:
		}
	}
}
