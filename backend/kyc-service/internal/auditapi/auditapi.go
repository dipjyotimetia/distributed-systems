// Package auditapi exposes the KYC audit log to operators over HTTP. The KYC
// service otherwise only speaks gRPC, and changing the gRPC contract is out of
// scope for the audit work, so these read-only routes run on their own listener
// (KYC_AUDIT_PORT), separate from the unauthenticated metrics port. The listener
// uses the same mutual-TLS settings as the gRPC server when MTLS_ENABLED=true.
// Callers must also present a valid JWT whose user id is on the KYC operator
// allowlist, like the gRPC operator methods. Restricting which pods can reach the
// port (a NetworkPolicy) is a deployment concern and is not enforced here.
package auditapi

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strconv"

	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/audit"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/auditapi/contract"
	"github.com/dipjyotimetia/distributed-systems/backend/kyc-service/internal/auth"
)

// Source is the part of the store the handlers read.
type Source interface {
	Audit(ctx context.Context, subjectType, subjectID string, limit int) ([]audit.Event, error)
	VerifyAudit(ctx context.Context) (audit.Report, error)
}

type Handler struct {
	Source    Source
	Secret    []byte
	Operators map[int64]bool
	// Verify limits full-chain verifications; nil verifies on every request.
	Verify *audit.Cache
}

var _ contract.ServerInterface = Handler{}

// Register mounts the operator audit routes on mux. The routes and their
// parameters come from contracts/openapi/kyc-audit.yaml (contract/openapi.gen.go).
func (h Handler) Register(mux *http.ServeMux) {
	contract.HandlerWithOptions(h, contract.StdHTTPServerOptions{
		BaseRouter:       mux,
		Middlewares:      []contract.MiddlewareFunc{h.operator},
		ErrorHandlerFunc: h.parameterError,
	})
}

// authorize requires a valid JWT whose user id is on the operator allowlist. It
// writes the 401 or 403 itself and reports whether the request may proceed.
func (h Handler) authorize(w http.ResponseWriter, r *http.Request) bool {
	w.Header().Set("Cache-Control", "no-store")
	id, err := auth.CustomerFromHeader(r.Header.Get("Authorization"), h.Secret)
	if err != nil {
		write(w, http.StatusUnauthorized, map[string]string{"message": "Sign in to continue"})
		return false
	}
	if !h.Operators[id] {
		write(w, http.StatusForbidden, map[string]string{"message": "Operations access is required"})
		return false
	}
	return true
}

func (h Handler) operator(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if h.authorize(w, r) {
			next.ServeHTTP(w, r)
		}
	})
}

// parameterError answers a query the generated wrapper could not bind. Generated
// binding runs before the middleware, so the operator check is repeated here: an
// unauthenticated or non-operator caller still gets 401 or 403, never a 400.
func (h Handler) parameterError(w http.ResponseWriter, r *http.Request, err error) {
	if !h.authorize(w, r) {
		return
	}
	message := "invalid query"
	var required *contract.RequiredParamError
	if errors.As(err, &required) {
		message = "subjectType and subjectId are required"
	}
	write(w, http.StatusBadRequest, map[string]string{"message": message})
}

// VerifyKycAuditLog answers 200 when the chain is intact and 409 with the first
// broken link when it is not, so a plain health probe can alert on the status code.
func (h Handler) VerifyKycAuditLog(w http.ResponseWriter, r *http.Request) {
	// Within the cache interval the previous result is returned; verifiedAt says
	// when the chain was actually checked.
	report, err := h.Verify.Verify(r.Context(), h.Source.VerifyAudit)
	if err != nil {
		log.Printf("kyc audit verify failed: %v", err)
		write(w, http.StatusInternalServerError, map[string]string{"message": "Could not verify the audit log"})
		return
	}
	code := http.StatusOK
	if !report.OK {
		code = http.StatusConflict
	}
	write(w, code, report)
}

// ListKycAuditEvents lists a subject's events. It reads the query from the request
// so the limit keeps its lenient parsing (an empty limit means the default).
func (h Handler) ListKycAuditEvents(w http.ResponseWriter, r *http.Request, _ contract.ListKycAuditEventsParams) {
	query := r.URL.Query()
	subjectType, subjectID := query.Get("subjectType"), query.Get("subjectId")
	if subjectType == "" || subjectID == "" {
		write(w, http.StatusBadRequest, map[string]string{"message": "subjectType and subjectId are required"})
		return
	}
	limit := 100
	if value := query.Get("limit"); value != "" {
		parsed, err := strconv.Atoi(value)
		if err != nil || parsed < 1 || parsed > 500 {
			write(w, http.StatusBadRequest, map[string]string{"message": "limit must be between 1 and 500"})
			return
		}
		limit = parsed
	}
	events, err := h.Source.Audit(r.Context(), subjectType, subjectID, limit)
	if err != nil {
		log.Printf("kyc audit list failed: %v", err)
		write(w, http.StatusInternalServerError, map[string]string{"message": "Could not read the audit log"})
		return
	}
	write(w, http.StatusOK, map[string]any{"items": events})
}

func write(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}
