package traffic

import (
	"os"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
)

// The usernames are only useful if the bank seeded them, so read the lists it seeds from.
func TestSeededNamesMatchTheBank(t *testing.T) {
	raw, err := os.ReadFile("../../../backend/user-service/Program.cs")
	if err != nil {
		t.Fatal(err)
	}
	source := string(raw)
	quoted := regexp.MustCompile(`"([^"]+)"`)
	words := func(text string) (out []string) {
		for _, m := range quoted.FindAllStringSubmatch(text, -1) {
			out = append(out, m[1])
		}
		return out
	}
	names := map[string][2]string{}
	for _, m := range regexp.MustCompile(`\["([a-zA-Z-]+)"\] = \(\s*new\[\] \{([^}]*)\},\s*new\[\] \{([^}]*)\}\)`).FindAllStringSubmatch(source, -1) {
		names[m[1]] = [2]string{strings.ToLower(strings.Join(words(m[2]), " ")), strings.ToLower(strings.Join(words(m[3]), " "))}
	}
	_, cycle, _ := strings.Cut(source, "LocaleCycle = new[]")
	cycle, _, _ = strings.Cut(cycle, "}")
	var got []string
	for range seededEnglish - 1 {
		got = append(got, seededNames[0].locale)
	}
	for _, entry := range seededNames {
		got = append(got, entry.locale)
		if names[entry.locale] != [2]string{entry.first, entry.last} {
			t.Errorf("%s: names differ from the bank's", entry.locale)
		}
	}
	if want := words(cycle); strings.Join(got, " ") != strings.Join(want, " ") {
		t.Errorf("locales are %v, the bank uses %v", got, want)
	}
	// Known rows of a seeded database.
	for n, want := range map[int]string{1: "harper.clark.001", 2: "ava.thompson.002", 3: "noah.martin.003"} {
		if got := SeededUsername(n); got != want {
			t.Errorf("customer %d is %s, want %s", n, got, want)
		}
	}
}

func TestLevelStaysInBoundsAndReturnsToTheMean(t *testing.T) {
	cfg := config.Traffic{Organic: true, MinUsers: 2, MeanUsers: 5, MaxUsers: 12, Reversion: 0.25, Volatility: 0,
		UpdateEvery: time.Second, ArrivalDelay: 2 * time.Second}
	l := newLevel(cfg)
	l.uniform = func() float64 { return 0.5 }
	push := 100.0
	l.normal = func() float64 { return push }
	l.cfg.Volatility = 1
	now := time.Unix(0, 0)
	busy, fast := l.now(now)
	if busy != 12 {
		t.Fatalf("level after a large push is %d, want the ceiling 12", busy)
	}
	l.cfg.Volatility = 0
	var calm int
	var slow time.Duration
	for range 40 {
		now = now.Add(2 * time.Second)
		calm, slow = l.now(now)
	}
	if calm != 5 {
		t.Errorf("level settled at %d, want the mean 5", calm)
	}
	if fast >= slow {
		t.Errorf("arrivals wait %s when busy and %s when calm; busy must be faster", fast, slow)
	}
	l.cfg.Volatility, push = 1, -100
	if quiet, _ := l.now(now.Add(2 * time.Second)); quiet != 2 {
		t.Errorf("level after a large drop is %d, want the floor 2", quiet)
	}
}

func TestErrorChanceRisesAtTheMarkedMinutes(t *testing.T) {
	cfg := config.Traffic{ErrorChance: 0.05, SpikeError: 0.6, SpikeMinutes: []int{10, 59}, SpikeDuration: 2}
	for minute, want := range map[int]float64{9: 0.05, 10: 0.6, 11: 0.6, 12: 0.05, 59: 0.6, 0: 0.6, 1: 0.05} {
		if got := errorChance(cfg, time.Date(2026, 1, 1, 8, minute, 0, 0, time.UTC)); got != want {
			t.Errorf("minute %d: chance %v, want %v", minute, got, want)
		}
	}
}

func TestChoicesHonourWeightsAndDisabled(t *testing.T) {
	cfg := config.Config{Weights: map[string]int{"money": 0, "incidents": 3}, Disabled: map[string]bool{"statements": true}}
	got := map[string]int{}
	for _, c := range Choices(cfg) {
		got[c.Name] = c.Weight
	}
	if _, ok := got["money"]; ok {
		t.Error("a journey with weight 0 is in the traffic")
	}
	if got["incidents"] != 3 {
		t.Error("the configured weight was not used")
	}
	if _, ok := got["statements"]; ok {
		t.Error("a disabled journey is in the traffic")
	}
	if got["browse"] == 0 {
		t.Error("default weights are gone")
	}
}
