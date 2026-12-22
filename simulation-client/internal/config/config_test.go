package config

import (
	"strings"
	"testing"
	"time"
)

func TestLoadDefaults(t *testing.T) {
	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Targets["TARGET_BASE_URL"] != "http://localhost:3000" || cfg.Kafka.Brokers != nil || cfg.Traffic.MinThink != time.Second {
		t.Errorf("unexpected defaults: %+v", cfg)
	}
}

func TestLoadReportsEveryBadValue(t *testing.T) {
	t.Setenv("TOTAL_USERS", "many")
	t.Setenv("BURST_ENABLED", "maybe")
	t.Setenv("JOURNEY_WEIGHTS", "money=5,browse")
	t.Setenv("MIN_ACTION_DELAY", "9000")
	_, err := Load()
	if err == nil {
		t.Fatal("bad settings were accepted")
	}
	for _, want := range []string{"TOTAL_USERS", "BURST_ENABLED", "JOURNEY_WEIGHTS", "MAX_ACTION_DELAY"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error does not mention %s: %v", want, err)
		}
	}
}

func TestLoadLists(t *testing.T) {
	t.Setenv("KAFKA_BROKERS", "a:9092, b:9092,")
	t.Setenv("JOURNEYS_DISABLED", "cards")
	t.Setenv("JOURNEY_WEIGHTS", "money=0")
	t.Setenv("ERROR_INJECTION_ENABLED", "false")
	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if weight, ok := cfg.Weights["money"]; !ok || weight != 0 || !cfg.Disabled["cards"] || len(cfg.Kafka.Brokers) != 2 || cfg.Traffic.ErrorChance != 0 {
		t.Errorf("unexpected settings: %+v", cfg)
	}
}
