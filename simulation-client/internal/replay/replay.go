// Package replay re-drives recorded requests against a running bank and compares what comes back.
package replay

import (
	"cmp"
	"context"
	"encoding/json"
	"fmt"
	"math"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
)

// Difference is one way a replayed response departed from the recorded one.
type Difference struct {
	Seq       int64  `json:"seq"`
	Session   string `json:"session"`
	Operation string `json:"operation"`
	Problem   string `json:"problem"`
}

type Report struct {
	Requests    int          `json:"requests"`
	Differences []Difference `json:"differences"`
}

// pollWait bounds each recorded poll.
const pollWait = time.Minute

// HTTP sends the recorded requests again. Requests wait for what they waited for originally: the
// previous request of their journey, their session's last reply before them, and any reply they take
// an id from. Everything else overlaps, as it did when it was recorded. Speed multiplies the
// recorded pace; 0 leaves out the pauses.
func HTTP(ctx context.Context, c *client.Client, entries []recording.HTTP, credentials map[string]string, speed float64) (Report, error) {
	entries = slices.Clone(entries)
	slices.SortFunc(entries, func(a, b recording.HTTP) int { return cmp.Compare(a.Seq, b.Seq) })
	resolver := client.NewResolver(credentials)
	sessions := map[string]*client.Session{}
	done := make(map[int64]chan struct{}, len(entries))
	first := int64(math.MaxInt64)
	for _, entry := range entries {
		done[entry.Seq] = make(chan struct{})
		first = min(first, entry.StartMs)
		if sessions[entry.Session] == nil {
			sessions[entry.Session] = c.NamedSession(entry.Session)
		}
	}
	problems := make([][]string, len(entries))
	started := time.Now()
	waits := dependencies(entries)
	var running sync.WaitGroup
	for i, entry := range entries {
		running.Go(func() {
			defer close(done[entry.Seq])
			for _, seq := range waits[i] {
				select {
				case <-done[seq]:
				case <-ctx.Done():
					return
				}
			}
			if speed > 0 {
				due := started.Add(time.Duration(float64(entry.StartMs-first)/speed) * time.Millisecond)
				select {
				case <-time.After(time.Until(due)):
				case <-ctx.Done():
					return
				}
			}
			response, err := sessions[entry.Session].Replay(ctx, entry, resolver, pollWait)
			problems[i] = compare(entry, response, err)
		})
	}
	running.Wait()
	report := Report{Requests: len(entries), Differences: []Difference{}}
	for i, entry := range entries {
		for _, problem := range problems[i] {
			report.Differences = append(report.Differences, Difference{entry.Seq, entry.Session, entry.Operation, problem})
		}
	}
	return report, ctx.Err()
}

// dependencies returns, for each entry, the earlier entries it must follow. Entries are in the
// order they were answered, so every dependency points backwards and nothing can wait in a circle.
func dependencies(entries []recording.HTTP) [][]int64 {
	out := make([][]int64, len(entries))
	known := make(map[int64]bool, len(entries))
	lastOfGroup := map[int64]int64{}
	bySession := map[string][]recording.HTTP{}
	for i, entry := range entries {
		if seq, ok := lastOfGroup[entry.Group]; ok {
			out[i] = append(out[i], seq)
		}
		session := bySession[entry.Session]
		for j := len(session) - 1; j >= 0; j-- {
			if session[j].OffsetMs <= entry.StartMs {
				out[i] = append(out[i], session[j].Seq)
				break
			}
		}
		for _, seq := range client.References(entry) {
			if known[seq] {
				out[i] = append(out[i], seq)
			}
		}
		known[entry.Seq] = true
		lastOfGroup[entry.Group] = entry.Seq
		bySession[entry.Session] = append(session, entry)
	}
	return out
}

func compare(entry recording.HTTP, response *client.Response, err error) []string {
	if err != nil {
		return []string{err.Error()}
	}
	if response.Status != entry.Status {
		return []string{fmt.Sprintf("status %d, recorded %d: %.200s", response.Status, entry.Status, response.Raw)}
	}
	var problems []string
	shape("", entry.Response, response.JSON, &problems)
	return problems
}

// shape reports fields that disappeared or changed type. Values differ by design, new fields are a
// compatible change, and a null says nothing about the type.
func shape(path string, want, got any, problems *[]string) {
	if want == nil || got == nil {
		return
	}
	switch want := want.(type) {
	case map[string]any:
		object, ok := got.(map[string]any)
		if !ok {
			break
		}
		for key, value := range want {
			next, present := object[key]
			if !present {
				if value != nil {
					*problems = append(*problems, fmt.Sprintf("%s is missing", strings.TrimPrefix(path+"."+key, ".")))
				}
				continue
			}
			shape(path+"."+key, value, next, problems)
		}
		slices.Sort(*problems)
		return
	case []any:
		list, ok := got.([]any)
		if !ok {
			break
		}
		if len(want) > 0 && len(list) > 0 {
			shape(path+".0", want[0], list[0], problems)
		}
		return
	}
	if kind(want) != kind(got) {
		*problems = append(*problems, fmt.Sprintf("%s is %s, recorded %s", strings.TrimPrefix(path, "."), kind(got), kind(want)))
	}
}

func kind(v any) string {
	switch v.(type) {
	case map[string]any:
		return "an object"
	case []any:
		return "a list"
	case string:
		return "text"
	case bool:
		return "true or false"
	case json.Number, float64:
		return "a number"
	default:
		return fmt.Sprintf("%T", v)
	}
}
