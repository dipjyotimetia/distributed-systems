// Package config reads the simulator's settings from the environment.
package config

import (
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

type Config struct {
	// Targets maps a client.Target name to its base URL. An empty URL disables what needs it.
	Targets map[string]string
	Timeout time.Duration
	Retries int

	Kafka Kafka

	// Credentials are referred to by name in recordings and never written to them.
	Credentials map[string]string
	TotalUsers  int

	Traffic Traffic

	// Disabled journeys never run. Weights override a journey's share of the traffic.
	Disabled map[string]bool
	Weights  map[string]int

	TLS      TLS
	HTTPAddr string
}

type Kafka struct {
	Brokers           []string
	SchemaRegistryURL string
	Mechanism         string
	Username          string
	Password          string
}

type TLS struct{ CA, Cert, Key string }

// Traffic drives the continuous mode. The number of active sessions follows a mean-reverting
// random walk with occasional spikes, so throughput looks like production rather than a square wave.
type Traffic struct {
	Organic         bool
	FixedUsers      int
	MinUsers        float64
	MeanUsers       float64
	MaxUsers        float64
	Reversion       float64
	Volatility      float64
	UpdateEvery     time.Duration
	UpdateJitter    float64
	SpikeChance     float64
	SpikeMagnitude  float64
	ArrivalDelay    time.Duration
	SessionDuration time.Duration
	MinThink        time.Duration
	MaxThink        time.Duration
	ExistingPercent int
	ErrorChance     float64
	SpikeError      float64
	SpikeMinutes    []int
	SpikeDuration   int
	ReportEvery     time.Duration
}

// Load reads the environment. It reports every invalid value at once.
func Load() (Config, error) {
	e := &env{}
	cfg := Config{
		Targets: map[string]string{
			"TARGET_BASE_URL":          e.str("TARGET_BASE_URL", "http://localhost:3000"),
			"API_GATEWAY_URL":          e.str("API_GATEWAY_URL", ""),
			"OPENBANKING_URL":          e.str("OPENBANKING_URL", ""),
			"AI_SERVICE_URL":           e.str("AI_SERVICE_URL", ""),
			"NOTIFICATION_SERVICE_URL": e.str("NOTIFICATION_SERVICE_URL", ""),
			"KYC_AUDIT_URL":            e.str("KYC_AUDIT_URL", ""),
		},
		Timeout: e.ms("REQUEST_TIMEOUT", 15000),
		Retries: e.int("MAX_RETRIES", 5),
		Kafka: Kafka{
			Brokers:           e.list("KAFKA_BROKERS"),
			SchemaRegistryURL: e.str("SCHEMA_REGISTRY_URL", ""),
			Mechanism:         e.str("KAFKA_SASL_MECHANISM", ""),
			Username:          e.str("KAFKA_SASL_USERNAME", ""),
			Password:          e.str("KAFKA_SASL_PASSWORD", ""),
		},
		Credentials: map[string]string{
			"SIM_USER_PASSWORD":            e.str("SIM_USER_PASSWORD", "SimUser123!"),
			"SIM_OPERATOR_USERNAME":        e.str("SIM_OPERATOR_USERNAME", ""),
			"SIM_OPERATOR_PASSWORD":        e.str("SIM_OPERATOR_PASSWORD", ""),
			"SIM_SECOND_OPERATOR_USERNAME": e.str("SIM_SECOND_OPERATOR_USERNAME", ""),
			"SIM_SECOND_OPERATOR_PASSWORD": e.str("SIM_SECOND_OPERATOR_PASSWORD", ""),
			"OPS_WEBHOOK_TOKEN":            e.str("OPS_WEBHOOK_TOKEN", ""),
			"DISPUTES_INTERNAL_TOKEN":      e.str("DISPUTES_INTERNAL_TOKEN", ""),
		},
		TotalUsers: e.int("TOTAL_USERS", 1000),
		Traffic: Traffic{
			Organic:         e.bool("BURST_ENABLED", true),
			FixedUsers:      e.int("CONCURRENT_USERS", 10),
			MinUsers:        e.float("BURST_BASE_USERS", 2),
			MeanUsers:       e.float("TRAFFIC_MEAN_USERS", 5),
			MaxUsers:        e.float("BURST_PEAK_USERS", 14),
			Reversion:       e.float("TRAFFIC_REVERSION", 0.25),
			Volatility:      e.float("TRAFFIC_VOLATILITY", 2.2),
			UpdateEvery:     e.ms("TRAFFIC_UPDATE_MS", 5000),
			UpdateJitter:    e.float("TRAFFIC_UPDATE_JITTER", 0.5),
			SpikeChance:     e.float("TRAFFIC_SPIKE_CHANCE", 0.07),
			SpikeMagnitude:  e.float("TRAFFIC_SPIKE_MAG", 8),
			ArrivalDelay:    e.ms("NEW_USER_DELAY", 2000),
			SessionDuration: e.ms("SESSION_DURATION_MS", 300000),
			MinThink:        e.ms("MIN_ACTION_DELAY", 1000),
			MaxThink:        e.ms("MAX_ACTION_DELAY", 5000),
			ExistingPercent: e.int("EXISTING_USER_PERCENTAGE", 80),
			ErrorChance:     e.float("ERROR_INJECTION_PROBABILITY", 0.05),
			SpikeError:      e.float("ERROR_SPIKE_PROBABILITY", 0.6),
			SpikeDuration:   e.int("ERROR_SPIKE_DURATION", 2),
			ReportEvery:     e.ms("METRICS_INTERVAL", 30000),
		},
		Disabled: map[string]bool{},
		Weights:  map[string]int{},
		TLS:      TLS{CA: e.str("MTLS_CA", ""), Cert: e.str("MTLS_CERT", ""), Key: e.str("MTLS_KEY", "")},
		HTTPAddr: e.str("HTTP_ADDR", ":3001"),
	}
	if !e.bool("ERROR_INJECTION_ENABLED", true) {
		cfg.Traffic.ErrorChance, cfg.Traffic.SpikeError = 0, 0
	}
	if e.bool("ERROR_SPIKE_ENABLED", true) {
		minutes := e.list("ERROR_SPIKE_MINUTES")
		if minutes == nil {
			minutes = []string{"10", "40"}
		}
		for _, minute := range minutes {
			cfg.Traffic.SpikeMinutes = append(cfg.Traffic.SpikeMinutes, e.parseInt("ERROR_SPIKE_MINUTES", minute))
		}
	}
	for _, name := range e.list("JOURNEYS_DISABLED") {
		cfg.Disabled[name] = true
	}
	for _, pair := range e.list("JOURNEY_WEIGHTS") {
		name, weight, ok := strings.Cut(pair, "=")
		if !ok {
			e.errs = append(e.errs, fmt.Errorf("JOURNEY_WEIGHTS: %q is not name=weight", pair))
			continue
		}
		cfg.Weights[name] = e.parseInt("JOURNEY_WEIGHTS", weight)
	}
	if t := cfg.Traffic; t.MaxThink < t.MinThink {
		e.errs = append(e.errs, errors.New("MAX_ACTION_DELAY is less than MIN_ACTION_DELAY"))
	}
	if t := cfg.Traffic; t.MaxUsers < t.MinUsers {
		e.errs = append(e.errs, errors.New("BURST_PEAK_USERS is less than BURST_BASE_USERS"))
	}
	if cfg.TotalUsers < 1 {
		e.errs = append(e.errs, errors.New("TOTAL_USERS must be at least 1"))
	}
	return cfg, errors.Join(e.errs...)
}

type env struct{ errs []error }

func (e *env) str(name, fallback string) string {
	if value := strings.TrimSpace(os.Getenv(name)); value != "" {
		return value
	}
	return fallback
}

func (e *env) list(name string) []string {
	var out []string
	for item := range strings.SplitSeq(os.Getenv(name), ",") {
		if item = strings.TrimSpace(item); item != "" {
			out = append(out, item)
		}
	}
	return out
}

func (e *env) parseInt(name, text string) int {
	n, err := strconv.Atoi(strings.TrimSpace(text))
	if err != nil || n < 0 {
		e.errs = append(e.errs, fmt.Errorf("%s: %q is not a whole number of 0 or more", name, text))
	}
	return n
}

func (e *env) int(name string, fallback int) int {
	if text := e.str(name, ""); text != "" {
		return e.parseInt(name, text)
	}
	return fallback
}

func (e *env) ms(name string, fallback int) time.Duration {
	return time.Duration(e.int(name, fallback)) * time.Millisecond
}

func (e *env) float(name string, fallback float64) float64 {
	text := e.str(name, "")
	if text == "" {
		return fallback
	}
	f, err := strconv.ParseFloat(text, 64)
	if err != nil || f < 0 {
		e.errs = append(e.errs, fmt.Errorf("%s: %q is not a number of 0 or more", name, text))
	}
	return f
}

func (e *env) bool(name string, fallback bool) bool {
	text := e.str(name, "")
	if text == "" {
		return fallback
	}
	b, err := strconv.ParseBool(text)
	if err != nil {
		e.errs = append(e.errs, fmt.Errorf("%s: %q is not true or false", name, text))
	}
	return b
}
