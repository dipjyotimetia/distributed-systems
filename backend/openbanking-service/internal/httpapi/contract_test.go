package httpapi

import (
	"os"
	"strings"
	"testing"
)

// TestRoutesAreInTheContract keeps contracts/openapi/openbanking.yaml in step with
// the routes the server registers: every served path must be documented.
func TestRoutesAreInTheContract(t *testing.T) {
	raw, err := os.ReadFile("../../../../contracts/openapi/openbanking.yaml")
	if err != nil {
		t.Fatal(err)
	}
	spec := string(raw)
	for _, path := range []string{
		"/api/v1/health",
		"/api/v1/openbanking/recipients",
		"/api/v1/openbanking/consents",
		"/api/v1/openbanking/consents/{id}/revoke",
		"/api/v1/openbanking/consents/{id}/data-access",
		"/cds-au/v1/token",
		"/cds-au/v1/banking/accounts",
		"/cds-au/v1/banking/accounts/{accountId}/transactions",
	} {
		if !strings.Contains(spec, "\n  "+path+":\n") {
			t.Errorf("%s is served but missing from contracts/openapi/openbanking.yaml", path)
		}
	}
}
