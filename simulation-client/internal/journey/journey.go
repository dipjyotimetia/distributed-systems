// Package journey is what the simulator does at the bank: one function per customer, partner or
// operator task, each checking the outcome a real user would notice.
package journey

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"math/rand/v2"
	"runtime/debug"
	"slices"
	"strings"
	"sync"
	"time"

	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/trace"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/events"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

// M and Call shorten request literals.
type (
	M    = map[string]any
	Call = client.Call
)

// settle is how long asynchronous work (workflows, outbox, consumers) may take to show.
const settle = 45 * time.Second

// Journey is one task.
type Journey struct {
	Name string
	Run  func(*T)
	// Weight is the journey's share of continuous traffic; 0 keeps it out.
	Weight int
	// OptIn journeys run only when named, because the default deployment does not have what they need.
	OptIn bool
}

// Env is what every journey shares.
type Env struct {
	Config config.Config
	Client *client.Client
	Stats  *telemetry.Stats
	// Events is nil when Kafka is not configured.
	Events *events.Watcher
	// Traffic is true in continuous mode, where customers come back and limits are expected.
	Traffic bool

	mu        sync.Mutex
	operators map[string]*operator
}

type operator struct {
	mu       sync.Mutex
	session  *client.Session
	loggedIn bool
}

type (
	failure struct{ err error }
	skipped struct{ reason string }
)

// Outcome of a journey.
const (
	Passed  = "passed"
	Failed  = "failed"
	Skipped = "skipped"
	// Limited is a customer the bank held back with a documented limit. Only traffic expects it.
	Limited = "limited"
)

type Result struct {
	Journey string
	Outcome string
	Detail  string
	Notes   []string
	Took    time.Duration
}

// T runs one journey. Its helpers stop the journey at the first problem, like testing.T.
type T struct {
	context.Context
	env      *Env
	customer *Customer
	notes    []string
}

// Execute runs j. A nil customer makes the journey start with a new one if it needs one.
func Execute(ctx context.Context, env *Env, j Journey, customer *Customer) (result Result) {
	started := time.Now()
	ctx, span := telemetry.Tracer().Start(ctx, "journey "+j.Name, trace.WithAttributes(attribute.String("simulation.journey", j.Name)))
	t := &T{Context: env.Client.Group(ctx), env: env, customer: customer}
	result = Result{Journey: j.Name, Outcome: Passed}
	defer func() {
		switch problem := recover().(type) {
		case nil:
		case skipped:
			result.Outcome, result.Detail = Skipped, problem.reason
		case failure:
			result.Outcome, result.Detail = Failed, problem.err.Error()
			if env.Traffic && limited(problem.err) {
				result.Outcome = Limited
			}
			if ctx.Err() != nil {
				result.Outcome, result.Detail = Skipped, "stopped"
			}
		default:
			// A bug in one journey must not end the whole simulation.
			result.Outcome, result.Detail = Failed, fmt.Sprintf("panic: %v", problem)
			slog.ErrorContext(ctx, "journey panicked", "journey", j.Name, "panic", problem, "stack", string(debug.Stack()))
		}
		result.Notes, result.Took = t.notes, time.Since(started)
		env.Stats.Journey(j.Name, result.Outcome)
		if result.Outcome == Failed {
			span.SetStatus(codes.Error, result.Detail)
		}
		span.End()
	}()
	j.Run(t)
	return result
}

// limitCodes are the refusals a busy returning customer runs into without anything being wrong.
var limitCodes = []string{"LIMIT", "VELOCITY", "INSUFFICIENT", "Insufficient", "limit", "FRAUD"}

func limited(err error) bool {
	var status *client.StatusError
	if !errors.As(err, &status) || status.Status >= 500 {
		return false
	}
	return status.Status == 429 || slices.ContainsFunc(limitCodes, func(code string) bool { return strings.Contains(status.Body, code) })
}

func (t *T) Fail(format string, args ...any) { panic(failure{fmt.Errorf(format, args...)}) }
func (t *T) Skip(format string, args ...any) { panic(skipped{fmt.Sprintf(format, args...)}) }

// Note reports a part of the journey that could not run here.
func (t *T) Note(format string, args ...any) { t.notes = append(t.notes, fmt.Sprintf(format, args...)) }

func (t *T) Check(ok bool, format string, args ...any) {
	if !ok {
		t.Fail(format, args...)
	}
}

func (t *T) Equal(what string, got, want any) {
	t.Check(fmt.Sprint(got) == fmt.Sprint(want), "%s is %v, want %v", what, got, want)
}

// Do sends one request and stops the journey if the status is not the expected one.
func (t *T) Do(s *client.Session, operation string, call Call) *client.Response {
	response, err := s.Do(t, operation, call)
	t.must(err)
	return response
}

// Poll repeats a read until path has one of values, or any value when none are given.
func (t *T) Poll(s *client.Session, operation string, call Call, path string, values ...any) *client.Response {
	response, err := s.Poll(t, operation, call, settle, path, values...)
	t.must(err)
	if response.Status >= 400 {
		t.must(&client.StatusError{Operation: operation, Status: response.Status, Body: string(response.Raw)})
	}
	return response
}

func (t *T) must(err error) {
	if missing := (*client.NotConfiguredError)(nil); errors.As(err, &missing) {
		t.Skip("%s", missing)
	}
	if err != nil {
		panic(failure{err})
	}
}

// Need skips the journey when a target is not configured.
func (t *T) Need(targets ...client.Target) {
	for _, target := range targets {
		if !t.env.Client.Configured(target) {
			t.Skip("%s is not set", target)
		}
	}
}

// Has reports whether a target is configured, and notes what is left out when it is not.
func (t *T) Has(target client.Target, what string) bool {
	if t.env.Client.Configured(target) {
		return true
	}
	t.Note("%s not run: %s is not set", what, target)
	return false
}

// Credential returns a configured secret or skips the journey.
func (t *T) Credential(name string) client.Var {
	value := t.env.Config.Credentials[name]
	if value == "" {
		t.Skip("%s is not set", name)
	}
	return client.Credential(name, value)
}

// Event waits for a record on a topic. Without Kafka it notes that the check did not run.
func (t *T) Event(topic, what string, match func(events.Event) bool) (events.Event, bool) {
	if t.env.Events == nil {
		t.Note("%s not checked: KAFKA_BROKERS is not set", what)
		return events.Event{}, false
	}
	event, err := t.env.Events.Wait(t, topic, settle, match)
	if err != nil {
		t.Fail("%s: %v", what, err)
	}
	return event, true
}

// TransactionEvent waits for a transaction's event in the given status.
func (t *T) TransactionEvent(id client.Var, status string) (events.Event, bool) {
	return t.Event(events.TransactionEvents, "transaction event", func(e events.Event) bool {
		return e.Field("transaction_id") == id.String() && e.Field("status") == status
	})
}

// Customer is someone signed in at the frontend.
type Customer struct {
	*client.Session
	ID       client.Var
	Username client.Var
	Password client.Var
	// Everyday and Savings are AUD accounts.
	Everyday, Savings client.Var
}

// Customer returns the customer this journey acts for, joining the bank first if there is none.
func (t *T) Customer() *Customer {
	if t.customer == nil {
		t.customer = t.Join()
	}
	return t.customer
}

const opening = 5000

// Join registers a new customer, signs in and opens the two accounts most journeys use.
func (t *T) Join() *Customer {
	c := &Customer{Session: t.env.Client.Session("customer"), Username: client.Username(), Password: t.Credential("SIM_USER_PASSWORD")}
	registered := t.Do(c.Session, "users.register", Call{Body: M{
		"username": c.Username, "email": client.Sprintf("%s@example.test", c.Username), "password": c.Password}})
	c.ID = registered.Ref("id")
	t.SignIn(c)
	c.Everyday = t.Open(c, "CHECKING", "AUD", opening).Ref("id")
	c.Savings = t.Open(c, "SAVINGS", "AUD", opening).Ref("id")
	return c
}

// Return signs a seeded customer in and finds their AUD accounts, opening what is missing.
func (t *T) Return(username string) *Customer {
	c := &Customer{Session: t.env.Client.Session("customer"), Username: client.Literal(username), Password: t.Credential("SIM_USER_PASSWORD")}
	c.ID = t.SignIn(c).Ref("id")
	accounts := t.Do(c.Session, "accounts.listAccounts", Call{Query: M{"size": 100}})
	for i := range accounts.List("content") {
		at := fmt.Sprintf("content.%d.", i)
		if accounts.Get(at+"currency") != "AUD" || accounts.Get(at+"status") != "ACTIVE" {
			continue
		}
		switch kind := accounts.Get(at + "accountType"); {
		case kind == "CHECKING" && c.Everyday.IsZero():
			c.Everyday = accounts.Ref(at + "id")
		case kind == "SAVINGS" && c.Savings.IsZero():
			c.Savings = accounts.Ref(at + "id")
		}
	}
	if c.Everyday.IsZero() {
		c.Everyday = t.Open(c, "CHECKING", "AUD", opening).Ref("id")
	}
	if c.Savings.IsZero() {
		c.Savings = t.Open(c, "SAVINGS", "AUD", opening).Ref("id")
	}
	return c
}

func (t *T) SignIn(c *Customer) *client.Response {
	return t.Do(c.Session, "users.login", Call{Body: M{"usernameOrEmail": c.Username, "password": c.Password}})
}

func (t *T) Open(c *Customer, kind, currency string, balance int) *client.Response {
	return t.Do(c.Session, "accounts.createAccount", Call{Body: M{"accountType": kind, "currency": currency, "initialBalance": balance}})
}

// Operator returns bank staff, signed in once per run. Second is the other person in a
// four-eyes check.
func (t *T) Operator() *client.Session       { return t.operator("SIM_OPERATOR") }
func (t *T) SecondOperator() *client.Session { return t.operator("SIM_SECOND_OPERATOR") }

func (t *T) HasSecondOperator() bool {
	return t.env.Config.Credentials["SIM_SECOND_OPERATOR_USERNAME"] != ""
}

func (t *T) operator(prefix string) *client.Session {
	username, password := t.Credential(prefix+"_USERNAME"), t.Credential(prefix+"_PASSWORD")
	t.env.mu.Lock()
	if t.env.operators == nil {
		t.env.operators = map[string]*operator{}
	}
	op := t.env.operators[prefix]
	if op == nil {
		op = &operator{session: t.env.Client.NamedSession(strings.ToLower(prefix))}
		t.env.operators[prefix] = op
	}
	t.env.mu.Unlock()
	op.mu.Lock()
	defer op.mu.Unlock()
	if !op.loggedIn {
		t.Do(op.session, "users.login", Call{Body: M{"usernameOrEmail": username, "password": password}})
		op.loggedIn = true
	}
	return op.session
}

// Balance reads an account's available balance in cents, so amounts can be compared exactly.
func (t *T) Balance(c *Customer, account client.Var) int64 {
	return t.Cents(t.Do(c.Session, "accounts.getAccount", Call{Path: M{"accountId": account}}).Get("availableBalance"))
}

func (t *T) Cents(amount string) int64 {
	whole, fraction, _ := strings.Cut(amount, ".")
	var cents int64
	_, err := fmt.Sscan(whole+(fraction + "00")[:2], &cents)
	t.Check(err == nil, "%q is not an amount", amount)
	return cents
}

// Amount picks a random amount with cents, as text.
func Amount(low, high int) string {
	return fmt.Sprintf("%d.%02d", low+rand.IntN(high-low), rand.IntN(100))
}

func pick[S ~[]E, E any](items S) E { return items[rand.IntN(len(items))] }

// CheckNames reports journey names in the settings that do not exist, so a typo cannot leave a
// journey running, or without its weight.
func CheckNames(cfg config.Config) error {
	names := slices.Concat(slices.Collect(maps.Keys(cfg.Disabled)), slices.Collect(maps.Keys(cfg.Weights)))
	_, err := Find(cfg, slices.Sorted(slices.Values(names)))
	return err
}

// Find returns the journeys with these names. No names means all that are neither opt-in nor disabled.
func Find(cfg config.Config, names []string) ([]Journey, error) {
	var out []Journey
	if len(names) == 0 {
		for _, j := range All {
			if !j.OptIn && !cfg.Disabled[j.Name] {
				out = append(out, j)
			}
		}
		return out, nil
	}
	for _, name := range names {
		i := slices.IndexFunc(All, func(j Journey) bool { return j.Name == name })
		if i < 0 {
			return nil, fmt.Errorf("no journey called %q; the list command shows them", name)
		}
		out = append(out, All[i])
	}
	return out, nil
}
