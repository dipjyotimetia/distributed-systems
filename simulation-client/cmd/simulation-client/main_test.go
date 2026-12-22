package main

import (
	"errors"
	"io"
	"testing"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/journey"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

func TestVerdict(t *testing.T) {
	passed := journey.Result{Outcome: journey.Passed}
	partly := journey.Result{Outcome: journey.Passed, Notes: []string{"second approval not run"}}
	for name, test := range map[string]struct {
		result          journey.Result
		lenient, strict bool // whether check succeeds
	}{
		"passed":  {passed, true, true},
		"partly":  {partly, true, false},
		"skipped": {journey.Result{Outcome: journey.Skipped}, true, false},
		"failed":  {journey.Result{Outcome: journey.Failed}, false, false},
	} {
		env := &journey.Env{Stats: telemetry.NewStats()}
		for strict, want := range map[bool]bool{false: test.lenient, true: test.strict} {
			err := verdict(env, []journey.Result{passed, test.result}, false, strict, io.Discard)
			if (err == nil) != want || err != nil && !errors.Is(err, errFailed) {
				t.Errorf("%s with strict=%v: got %v, want success %v", name, strict, err, want)
			}
		}
	}
}
