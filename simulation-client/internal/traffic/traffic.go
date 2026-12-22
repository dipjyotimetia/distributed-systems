// Package traffic keeps a changing number of customers busy until it is stopped.
package traffic

import (
	"context"
	"log/slog"
	"math"
	"math/rand/v2"
	"slices"
	"sync"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/journey"
)

// drain is how long active sessions may take to finish when the simulator stops.
const drain = 20 * time.Second

// Run starts sessions until ctx ends, then waits for them to finish.
func Run(ctx context.Context, env *journey.Env) {
	cfg := env.Config.Traffic
	env.Traffic = true
	env.Client.Pace = func(ctx context.Context) {
		pause(ctx, cfg.MinThink+rand.N(cfg.MaxThink-cfg.MinThink+1))
	}
	choices := Choices(env.Config)
	slog.Info("simulating traffic", "target", env.Config.Targets["TARGET_BASE_URL"], "journeys", len(choices))

	// Sessions outlive ctx a little so that a stop does not cut a customer off mid-request.
	sessions, stop := context.WithCancel(context.WithoutCancel(ctx))
	defer stop()
	var active sync.WaitGroup
	slots := &gate{}
	level := newLevel(cfg)
	report := time.NewTicker(cfg.ReportEvery)
	defer report.Stop()
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case <-report.C:
				slog.Info("simulation metrics", env.Stats.Summary()...)
			}
		}
	}()

	for ctx.Err() == nil {
		target, wait := level.now(time.Now())
		if slots.enter(target) {
			active.Go(func() {
				defer slots.leave()
				env.Stats.Sessions(1)
				defer env.Stats.Sessions(-1)
				session(sessions, ctx.Done(), env, choices)
			})
		}
		pause(ctx, wait)
	}
	time.AfterFunc(drain, stop)
	active.Wait()
	slog.Info("simulation stopped", env.Stats.Summary()...)
}

type gate struct {
	mu sync.Mutex
	n  int
}

func (g *gate) enter(limit int) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.n >= limit {
		return false
	}
	g.n++
	return true
}

func (g *gate) leave() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.n--
}

// session is one customer's visit: sign in, then one journey after another.
func session(ctx context.Context, stopping <-chan struct{}, env *journey.Env, choices []Choice) {
	cfg := env.Config.Traffic
	deadline := time.Now().Add(cfg.SessionDuration)
	var customer *journey.Customer
	arrive := journey.Journey{Name: "arrive", Run: func(t *journey.T) {
		if rand.IntN(100) < cfg.ExistingPercent {
			customer = t.Return(SeededUsername(1 + rand.IntN(env.Config.TotalUsers)))
		} else {
			customer = t.Join()
		}
	}}
	if !log(ctx, journey.Execute(ctx, env, arrive, nil)) {
		return
	}
	for time.Now().Before(deadline) && ctx.Err() == nil {
		select {
		case <-stopping:
			return
		default:
		}
		next := pick(choices)
		if rand.Float64() < errorChance(cfg, time.Now()) {
			next = mistakes
		}
		log(ctx, journey.Execute(ctx, env, next, customer))
	}
}

var mistakes = journey.All[slices.IndexFunc(journey.All, func(j journey.Journey) bool { return j.Name == "mistakes" })]

func log(ctx context.Context, result journey.Result) bool {
	level := slog.LevelDebug
	if result.Outcome == journey.Failed {
		level = slog.LevelWarn
	}
	slog.Log(ctx, level, "journey finished", "journey", result.Journey, "outcome", result.Outcome, "detail", result.Detail, "took", result.Took.String())
	return result.Outcome == journey.Passed
}

// Choice is a journey and its share.
type Choice struct {
	journey.Journey
	Weight int
}

// Choices applies the configured weights to the journeys that take part in traffic.
func Choices(cfg config.Config) []Choice {
	var out []Choice
	for _, j := range journey.All {
		weight := j.Weight
		if configured, ok := cfg.Weights[j.Name]; ok {
			weight = configured
		}
		if weight > 0 && !cfg.Disabled[j.Name] {
			out = append(out, Choice{j, weight})
		}
	}
	return out
}

func pick(choices []Choice) journey.Journey {
	total := 0
	for _, c := range choices {
		total += c.Weight
	}
	if total == 0 {
		return mistakes
	}
	at := rand.IntN(total)
	for _, c := range choices {
		if at -= c.Weight; at < 0 {
			return c.Journey
		}
	}
	return choices[len(choices)-1].Journey
}

// errorChance rises at fixed minutes of the hour, so a short look at a dashboard has a spike to find.
func errorChance(cfg config.Traffic, now time.Time) float64 {
	for _, mark := range cfg.SpikeMinutes {
		if since := (now.Minute() - mark + 60) % 60; since < cfg.SpikeDuration {
			return max(cfg.SpikeError, cfg.ErrorChance)
		}
	}
	return cfg.ErrorChance
}

// level is the number of concurrent sessions to aim for. It pulls back to the mean, wanders, and
// sometimes spikes (an Ornstein-Uhlenbeck walk), at an uneven pace so nothing about it is periodic.
type level struct {
	cfg     config.Traffic
	value   float64
	next    time.Time
	normal  func() float64
	uniform func() float64
}

func newLevel(cfg config.Traffic) *level {
	return &level{cfg: cfg, value: cfg.MeanUsers, normal: rand.NormFloat64, uniform: rand.Float64}
}

// now returns the sessions to allow and how long to wait before the next arrival.
func (l *level) now(at time.Time) (target int, wait time.Duration) {
	cfg := l.cfg
	if !cfg.Organic {
		return cfg.FixedUsers, max(cfg.ArrivalDelay, 10*time.Millisecond)
	}
	if !at.Before(l.next) {
		l.value += cfg.Reversion*(cfg.MeanUsers-l.value) + l.normal()*cfg.Volatility
		if l.uniform() < cfg.SpikeChance {
			l.value += l.uniform() * cfg.SpikeMagnitude
		}
		l.value = min(cfg.MaxUsers, max(cfg.MinUsers, l.value))
		l.next = at.Add(time.Duration(float64(cfg.UpdateEvery) * (1 + (l.uniform()-0.5)*2*cfg.UpdateJitter)))
	}
	busy := (l.value - cfg.MinUsers) / max(1, cfg.MaxUsers-cfg.MinUsers)
	slow, fast := 2*float64(cfg.ArrivalDelay), float64(cfg.ArrivalDelay)/4
	return max(1, int(math.Round(l.value))), max(time.Duration(slow-busy*(slow-fast)), 10*time.Millisecond)
}

func pause(ctx context.Context, d time.Duration) {
	select {
	case <-ctx.Done():
	case <-time.After(d):
	}
}
