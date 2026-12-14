package cases

import "testing"

func TestNormalizeReasonCode(t *testing.T) {
	code, err := NormalizeReasonCode(" unauthorized ")
	if err != nil || code != "UNAUTHORIZED" {
		t.Fatalf("%q %v", code, err)
	}
	code, err = NormalizeReasonCode("")
	if err != nil || code != "" {
		t.Fatalf("blank: %q %v", code, err)
	}
	if _, err = NormalizeReasonCode("MAYBE"); err == nil {
		t.Fatal("unknown code accepted")
	}
}
