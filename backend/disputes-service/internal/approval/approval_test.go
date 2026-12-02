package approval

import (
	"errors"
	"testing"
)

func amount(v int64) *int64 { return &v }

func TestParseThreshold(t *testing.T) {
	if p, err := ParseThreshold(""); err != nil || p.Enabled {
		t.Fatalf("empty must disable: %+v %v", p, err)
	}
	if p, err := ParseThreshold(" 50000 "); err != nil || !p.Enabled || p.ThresholdMinor != 50000 {
		t.Fatalf("%+v %v", p, err)
	}
	if p, err := ParseThreshold("0"); err != nil || !p.Enabled || p.ThresholdMinor != 0 {
		t.Fatalf("zero threshold: %+v %v", p, err)
	}
	for _, bad := range []string{"-1", "12.5", "abc", "1e3"} {
		if _, err := ParseThreshold(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestThresholdLogic(t *testing.T) {
	disabled := Policy{}
	if disabled.Required(amount(1_000_000_000)) || disabled.Required(nil) {
		t.Fatal("a disabled policy never requires approval")
	}
	policy := Policy{Enabled: true, ThresholdMinor: 50000}
	for _, tc := range []struct {
		name   string
		amount *int64
		want   bool
	}{
		{"below", amount(49999), false},
		{"equal is not above", amount(50000), false},
		{"above", amount(50001), true},
		{"zero", amount(0), false},
		{"unknown fails closed", nil, true},
	} {
		if got := policy.Required(tc.amount); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
	}
	always := Policy{Enabled: true}
	if !always.Required(amount(1)) || always.Required(amount(0)) {
		t.Fatal("zero threshold must require approval for any positive amount")
	}
}

func TestSameOperatorCannotApprove(t *testing.T) {
	if err := CheckApprover(8, 8); !errors.Is(err, ErrSameOperator) {
		t.Fatalf("same operator: %v", err)
	}
	if err := CheckApprover(8, 9); err != nil {
		t.Fatalf("different operator: %v", err)
	}
}
