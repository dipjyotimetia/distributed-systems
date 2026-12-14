package screen

import "testing"

func TestOutcome(t *testing.T) {
	if Outcome("passport") != "APPROVED" || Outcome("REJECT") != "REJECTED" || Outcome(" review ") != "REVIEW" {
		t.Fatal(Outcome("passport"), Outcome("REJECT"), Outcome(" review "))
	}
}

func TestAssessRequiresAStructuredDocumentID(t *testing.T) {
	if Assess(" au123456 ") != "APPROVED" || Assess("GB123456789012") != "APPROVED" {
		t.Fatal(Assess(" au123456 "), Assess("GB123456789012"))
	}
	if Assess(" reject ") != "REJECTED" {
		t.Fatal(Assess(" reject "))
	}
	for _, reference := range []string{"", "passport", "REVIEW", "A123456", "AU12345", "AU1234567890123"} {
		if Assess(reference) != "REVIEW" {
			t.Fatalf("%q screened as %s", reference, Assess(reference))
		}
	}
}
