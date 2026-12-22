// Command simulation-client acts as the bank's customers, partners and operators, records what
// it did, and replays recordings over HTTP and Kafka.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"os"
	"os/signal"
	"slices"
	"strings"
	"sync"
	"syscall"
	"text/tabwriter"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/events"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/journey"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/replay"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/traffic"
)

const usage = `Usage: simulation-client <command> [flags]

  run                      simulate customer traffic until stopped (the default)
  check [journey...]       run each journey once and report pass or fail
  record -out FILE [journey...]
                           run journeys once, or traffic with -for, and record HTTP and Kafka
  replay http FILE         send the recorded requests again and compare the replies
  replay kafka FILE        publish the recorded Kafka records again
  list                     show the journeys

Settings come from the environment; see README.md. "<command> -h" shows a command's flags.
`

// errFailed means the command worked and what it checked did not. Its details are already printed.
var errFailed = errors.New("failed")

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	err := run(ctx, os.Args[1:], os.Stdout)
	switch {
	case err == nil, errors.Is(err, flag.ErrHelp):
	case errors.Is(err, errFailed):
		os.Exit(1)
	default:
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(2)
	}
}

func run(ctx context.Context, args []string, out io.Writer) (err error) {
	command := "run"
	if len(args) > 0 {
		command, args = args[0], args[1:]
	}
	if command == "help" || command == "-h" || command == "--help" {
		fmt.Fprint(out, usage)
		return nil
	}
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	shutdown, err := telemetry.Init(ctx)
	if err != nil {
		return err
	}
	defer func() {
		flush, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := shutdown(flush); err != nil {
			slog.Warn("traces were not flushed", "error", err)
		}
	}()
	switch command {
	case "run":
		return runTraffic(ctx, cfg, args)
	case "check":
		return check(ctx, cfg, args, out)
	case "record":
		return record(ctx, cfg, args, out)
	case "replay":
		if len(args) > 0 && args[0] == "http" {
			return replayHTTP(ctx, cfg, args[1:], out)
		}
		if len(args) > 0 && args[0] == "kafka" {
			return replayKafka(ctx, cfg, args[1:], out)
		}
		return errors.New("replay needs http or kafka")
	case "list":
		return list(out)
	default:
		return fmt.Errorf("unknown command %q\n\n%s", command, usage)
	}
}

// parse accepts flags before and after positional arguments.
func parse(flags *flag.FlagSet, args []string) ([]string, error) {
	var positional []string
	for {
		if err := flags.Parse(args); err != nil {
			return nil, err
		}
		if flags.NArg() == 0 {
			return positional, nil
		}
		positional = append(positional, flags.Arg(0))
		args = flags.Args()[1:]
	}
}

// environment connects to the bank, and to Kafka when it is configured.
func environment(ctx context.Context, cfg config.Config, recorder *recording.Writer) (*journey.Env, func(), error) {
	if err := journey.CheckNames(cfg); err != nil {
		return nil, nil, fmt.Errorf("JOURNEYS_DISABLED or JOURNEY_WEIGHTS: %w", err)
	}
	stats := telemetry.NewStats()
	api, err := client.New(cfg, stats, recorder)
	if err != nil {
		return nil, nil, err
	}
	env := &journey.Env{Config: cfg, Client: api, Stats: stats}
	if len(cfg.Kafka.Brokers) == 0 {
		return env, func() {}, nil
	}
	connect, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	env.Events, err = events.Watch(connect, cfg.Kafka, events.Topics, stats, recorder)
	if err != nil {
		return nil, nil, err
	}
	return env, env.Events.Close, nil
}

func runTraffic(ctx context.Context, cfg config.Config, args []string) error {
	flags := flag.NewFlagSet("run", flag.ContinueOnError)
	length := flags.Duration("for", 0, "stop after this long; 0 runs until stopped")
	if _, err := parse(flags, args); err != nil {
		return err
	}
	env, closeEnv, err := environment(ctx, cfg, nil)
	if err != nil {
		return err
	}
	defer closeEnv()
	stopServer, err := serve(cfg.HTTPAddr, env.Stats)
	if err != nil {
		return err
	}
	defer stopServer()
	if *length > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, *length)
		defer cancel()
	}
	traffic.Run(ctx, env)
	return nil
}

// serve answers health probes and Prometheus.
func serve(addr string, stats *telemetry.Stats) (func(), error) {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { fmt.Fprintln(w, "ok") })
	mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; version=0.0.4")
		_ = stats.WritePrometheus(w) // the scraper has gone if this fails
	})
	listener, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	server := &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
			slog.Error("health server stopped", "error", err)
		}
	}()
	return func() { _ = server.Close() }, nil
}

func check(ctx context.Context, cfg config.Config, args []string, out io.Writer) error {
	flags := flag.NewFlagSet("check", flag.ContinueOnError)
	parallel := flags.Int("parallel", 4, "journeys to run at the same time")
	strict := flags.Bool("strict", false, "also fail when a journey, or a part of one, did not run")
	names, err := parse(flags, args)
	if err != nil {
		return err
	}
	journeys, err := journey.Find(cfg, names)
	if err != nil {
		return err
	}
	env, closeEnv, err := environment(ctx, cfg, nil)
	if err != nil {
		return err
	}
	defer closeEnv()
	results := runOnce(ctx, env, journeys, *parallel, out)
	return verdict(env, results, len(names) == 0, *strict, out)
}

func runOnce(ctx context.Context, env *journey.Env, journeys []journey.Journey, parallel int, out io.Writer) []journey.Result {
	results := make([]journey.Result, len(journeys))
	slots := make(chan struct{}, max(1, parallel))
	var running sync.WaitGroup
	var printing sync.Mutex
	for i, j := range journeys {
		slots <- struct{}{}
		running.Go(func() {
			defer func() { <-slots }()
			result := journey.Execute(ctx, env, j, nil)
			results[i] = result
			printing.Lock()
			defer printing.Unlock()
			fmt.Fprintf(out, "%-8s %-20s %6.1fs  %s\n", result.Outcome, result.Journey, result.Took.Seconds(), result.Detail)
			for _, note := range result.Notes {
				fmt.Fprintf(out, "%31s %s\n", "note:", note)
			}
		})
	}
	running.Wait()
	return results
}

func verdict(env *journey.Env, results []journey.Result, all, strict bool, out io.Writer) error {
	counts, partial := map[string]int{}, 0
	for _, result := range results {
		counts[result.Outcome]++
		if len(result.Notes) > 0 {
			partial++
		}
	}
	succeeded := env.Stats.Succeeded()
	var missing []string
	for _, op := range client.Operations {
		if !succeeded[op.ID] {
			missing = append(missing, op.ID)
		}
	}
	fmt.Fprintf(out, "\n%d passed, %d failed, %d skipped; %d of %d API operations succeeded at least once\n",
		counts[journey.Passed], counts[journey.Failed], counts[journey.Skipped], len(client.Operations)-len(missing), len(client.Operations))
	if len(missing) > 0 && all {
		fmt.Fprintf(out, "never succeeded: %s\n", strings.Join(missing, ", "))
	}
	if counts[journey.Failed] > 0 || strict && counts[journey.Skipped]+partial > 0 {
		return errFailed
	}
	return nil
}

func record(ctx context.Context, cfg config.Config, args []string, out io.Writer) (err error) {
	flags := flag.NewFlagSet("record", flag.ContinueOnError)
	path := flags.String("out", "", "file to write (required)")
	length := flags.Duration("for", 0, "record continuous traffic for this long instead of one run of each journey")
	watch := flags.Bool("kafka-only", false, "record Kafka for -for (or until stopped) and send no requests")
	parallel := flags.Int("parallel", 4, "journeys to run at the same time")
	names, err := parse(flags, args)
	if err != nil {
		return err
	}
	if *path == "" {
		return errors.New("record needs -out FILE")
	}
	if len(names) > 0 && (*watch || *length > 0) {
		return errors.New("name journeys, or use -for or -kafka-only, not both")
	}
	if *watch && len(cfg.Kafka.Brokers) == 0 {
		return errors.New("-kafka-only needs KAFKA_BROKERS")
	}
	// Seeded customers carry payees and hourly limits from one run to the next, so a recording made
	// with them would replay differently. New customers start the same every time.
	cfg.Traffic.ExistingPercent = 0
	journeys, err := journey.Find(cfg, names)
	if err != nil {
		return err
	}
	file, err := os.OpenFile(*path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, file.Close()) }()
	recorder := recording.NewWriter(file)
	env, closeEnv, err := environment(ctx, cfg, recorder)
	if err != nil {
		return err
	}
	if env.Events == nil {
		fmt.Fprintln(out, "KAFKA_BROKERS is not set, so only HTTP is recorded")
	}

	limited, cancel := ctx, func() {}
	if *length > 0 {
		limited, cancel = context.WithTimeout(ctx, *length)
	}
	defer cancel()
	var outcome error
	switch {
	case *watch:
		<-limited.Done()
	case *length > 0:
		traffic.Run(limited, env)
	default:
		outcome = verdict(env, runOnce(ctx, env, journeys, *parallel, out), false, false, out)
	}
	if env.Events != nil && !*watch {
		settle(ctx, env.Events, 3*time.Second)
	}
	closeEnv()
	requests, records, err := recorder.Flush()
	if err != nil {
		return err
	}
	fmt.Fprintf(out, "recorded %d requests and %d Kafka records in %s\n", requests, records, *path)
	return outcome
}

// settle returns once no record has arrived for quiet, so the outbox can finish.
func settle(ctx context.Context, watcher *events.Watcher, quiet time.Duration) {
	for {
		select {
		case <-watcher.Changed():
		case <-time.After(quiet):
			return
		case <-ctx.Done():
			return
		}
	}
}

func load(path string) (requests []recording.HTTP, records []recording.Kafka, err error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, nil, err
	}
	defer file.Close()
	entries, err := recording.Read(file)
	if err != nil {
		return nil, nil, fmt.Errorf("%s: %w", path, err)
	}
	for _, e := range entries {
		if e.HTTP != nil {
			requests = append(requests, *e.HTTP)
		}
		if e.Kafka != nil {
			records = append(records, *e.Kafka)
		}
	}
	return requests, records, nil
}

func replayHTTP(ctx context.Context, cfg config.Config, args []string, out io.Writer) error {
	flags := flag.NewFlagSet("replay http", flag.ContinueOnError)
	speed := flags.Float64("speed", 0, "multiple of the recorded pace; 0 is as fast as possible")
	copies := flags.Int("copies", 1, "replay this many times at once, each as different customers")
	compareEvents := flags.Bool("events", false, "also wait for the Kafka events the recording has")
	report := flags.String("report", "", "write the differences to this file as JSON")
	files, err := parse(flags, args)
	if err != nil {
		return err
	}
	if len(files) != 1 {
		return errors.New("replay http needs one recording")
	}
	if *copies < 1 || *speed < 0 {
		return errors.New("-copies must be at least 1 and -speed at least 0")
	}
	requests, records, err := load(files[0])
	if err != nil {
		return err
	}
	if len(requests) == 0 {
		return errors.New("the recording has no requests")
	}
	if *compareEvents && len(cfg.Kafka.Brokers) == 0 {
		return errors.New("-events needs KAFKA_BROKERS")
	}
	if !*compareEvents {
		cfg.Kafka.Brokers = nil
	}
	env, closeEnv, err := environment(ctx, cfg, nil)
	if err != nil {
		return err
	}
	defer closeEnv()

	reports := make([]replay.Report, *copies)
	failures := make([]error, *copies)
	var running sync.WaitGroup
	for i := range *copies {
		running.Go(func() {
			reports[i], failures[i] = replay.HTTP(ctx, env.Client, requests, cfg.Credentials, *speed)
		})
	}
	running.Wait()
	if err := errors.Join(failures...); err != nil {
		return err
	}
	total := replay.Report{Differences: []replay.Difference{}}
	for _, one := range reports {
		total.Requests += one.Requests
		total.Differences = append(total.Differences, one.Differences...)
	}
	for _, d := range total.Differences {
		fmt.Fprintf(out, "different  #%d %s %s: %s\n", d.Seq, d.Session, d.Operation, d.Problem)
	}
	missing := map[string]int{}
	if *compareEvents {
		missing = waitForKinds(ctx, env.Events, records, *copies)
		for _, kind := range slices.Sorted(maps.Keys(missing)) {
			fmt.Fprintf(out, "different  Kafka: %d fewer %q events than recorded\n", missing[kind], kind)
		}
	}
	fmt.Fprintf(out, "replayed %d requests, %d differences\n", total.Requests, len(total.Differences)+len(missing))
	if *report != "" {
		data, err := json.MarshalIndent(total, "", "  ")
		if err != nil {
			return err
		}
		if err := os.WriteFile(*report, append(data, '\n'), 0o600); err != nil {
			return err
		}
	}
	if len(total.Differences)+len(missing) > 0 {
		return errFailed
	}
	return nil
}

// waitForKinds waits until at least as many events of each kind arrived as were recorded, and
// returns what is still missing after 30 quiet seconds.
func waitForKinds(ctx context.Context, watcher *events.Watcher, records []recording.Kafka, copies int) map[string]int {
	recorded := make([]events.Event, 0, len(records))
	for _, r := range records {
		if !slices.ContainsFunc(r.Headers, func(h recording.KafkaHeader) bool { return h.Key == events.ReplayHeader }) {
			recorded = append(recorded, events.Event{Topic: r.Topic, Record: r, Fields: r.Decoded})
		}
	}
	want := events.Kinds(recorded)
	for {
		changed := watcher.Changed()
		got := events.Kinds(watcher.Seen())
		missing := map[string]int{}
		for kind, n := range want {
			if short := n*copies - got[kind]; short > 0 {
				missing[kind] = short
			}
		}
		if len(missing) == 0 {
			return missing
		}
		select {
		case <-changed:
		case <-ctx.Done():
			return missing
		case <-time.After(30 * time.Second):
			return missing
		}
	}
}

func replayKafka(ctx context.Context, cfg config.Config, args []string, out io.Writer) error {
	flags := flag.NewFlagSet("replay kafka", flag.ContinueOnError)
	brokers := flags.String("brokers", "", "brokers to publish to, comma separated (required, so a replay never goes to a default)")
	speed := flags.Float64("speed", 0, "multiple of the recorded pace; 0 is as fast as possible")
	topics := flags.String("topics", "", "only these topics, comma separated")
	suffix := flags.String("suffix", "", "add this to topic names, to replay beside the live topics")
	groups := flags.String("wait-groups", "", "wait until these consumer groups have read everything")
	dryRun := flags.Bool("dry-run", false, "show what would be published")
	files, err := parse(flags, args)
	if err != nil {
		return err
	}
	if len(files) != 1 {
		return errors.New("replay kafka needs one recording")
	}
	if *speed < 0 {
		return errors.New("-speed must be at least 0")
	}
	_, records, err := load(files[0])
	if err != nil {
		return err
	}
	opts := events.Options{RunID: client.UUID().String(), Speed: *speed, Topics: split(*topics), Suffix: *suffix}
	targets := map[string]int{}
	for _, r := range records {
		if len(opts.Topics) == 0 || slices.Contains(opts.Topics, r.Topic) {
			targets[r.Topic+opts.Suffix]++
		}
	}
	if len(targets) == 0 {
		return errors.New("the recording has no Kafka records for these topics")
	}
	names := slices.Sorted(maps.Keys(targets))
	if *dryRun {
		for _, name := range names {
			fmt.Fprintf(out, "would publish %d records to %s\n", targets[name], name)
		}
		return nil
	}
	if *brokers == "" {
		return errors.New("replay kafka needs -brokers")
	}
	cfg.Kafka.Brokers = split(*brokers)
	publisher, err := events.NewPublisher(cfg.Kafka)
	if err != nil {
		return err
	}
	defer publisher.Close()
	if opts.Suffix != "" {
		if err := publisher.EnsureTopics(ctx, names); err != nil {
			return err
		}
	}
	counts, err := publisher.Publish(ctx, records, opts)
	for _, name := range names {
		fmt.Fprintf(out, "published %d records to %s\n", counts[name], name)
	}
	if err != nil {
		return err
	}
	fmt.Fprintf(out, "every record has the header %s=%s\n", events.ReplayHeader, opts.RunID)
	if waiting := split(*groups); len(waiting) > 0 {
		if err := publisher.WaitConsumed(ctx, waiting, names, time.Minute); err != nil {
			return err
		}
		fmt.Fprintf(out, "read by %s\n", strings.Join(waiting, ", "))
	}
	return nil
}

func split(text string) []string {
	var out []string
	for item := range strings.SplitSeq(text, ",") {
		if item = strings.TrimSpace(item); item != "" {
			out = append(out, item)
		}
	}
	return out
}

func list(out io.Writer) error {
	w := tabwriter.NewWriter(out, 0, 4, 2, ' ', 0)
	fmt.Fprintln(w, "JOURNEY\tTRAFFIC WEIGHT\tCHECK")
	for _, j := range journey.All {
		when := "yes"
		if j.OptIn {
			when = "only when named"
		}
		fmt.Fprintf(w, "%s\t%d\t%s\n", j.Name, j.Weight, when)
	}
	return w.Flush()
}
