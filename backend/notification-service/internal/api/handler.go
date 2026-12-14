package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"strings"

	"github.com/dipjyotimetia/distributed-systems/backend/notification-service/internal/consumer"
	"github.com/golang-jwt/jwt/v5"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

const defaultLimit = 20

type EventReader interface {
	ForUser(context.Context, string, int) ([]*consumer.TransactionEvent, error)
	// MarkRead records receipts for ids. An empty list marks the latest 1000.
	// missing is true when an id is not in that window; nothing is written in that case.
	MarkRead(context.Context, string, []string) (marked int, unread int, missing bool, err error)
	UnreadCount(context.Context, string) (int, error)
}

// Handler wires HTTP routes to durable notification storage.
type Handler struct {
	events EventReader
	secret []byte
}

func NewHandler(events EventReader, secret []byte) http.Handler {
	h := &Handler{events: events, secret: secret}
	root := http.NewServeMux()
	root.Handle("/metrics", promhttp.Handler())
	OpenAPIHandlerFromMux(h, root)
	return root
}

func (h *Handler) NotificationHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (h *Handler) ListMyNotifications(w http.ResponseWriter, r *http.Request, params ListMyNotificationsParams) {
	userID, ok := customerID(r, h.secret)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "sign in to continue"})
		return
	}
	events, err := h.events.ForUser(r.Context(), userID, boundedLimit(params.Limit))
	writeEvents(w, events, err)
}

func (h *Handler) UnreadNotificationCount(w http.ResponseWriter, r *http.Request) {
	userID, ok := customerID(r, h.secret)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "sign in to continue"})
		return
	}
	unread, err := h.events.UnreadCount(r.Context(), userID)
	if err != nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "notification storage unavailable"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]int{"unread": unread})
}

func (h *Handler) MarkNotificationsRead(w http.ResponseWriter, r *http.Request) {
	userID, ok := customerID(r, h.secret)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "sign in to continue"})
		return
	}
	ids, bad := readIDs(r)
	if bad {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid read request"})
		return
	}
	marked, unread, missing, err := h.events.MarkRead(r.Context(), userID, ids)
	if err != nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "notification storage unavailable"})
		return
	}
	if missing {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "notification not found"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]int{"marked": marked, "unread": unread})
}

// ListNotifications returns only the caller's own notifications. It used to list everyone's latest
// notifications without authentication.
func (h *Handler) ListNotifications(w http.ResponseWriter, r *http.Request, params ListNotificationsParams) {
	caller, ok := authenticate(r, h.secret)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "sign in to continue"})
		return
	}
	events, err := h.events.ForUser(r.Context(), caller.userID, boundedLimit(params.Limit))
	writeEvents(w, events, err)
}

// ListUserNotifications serves one user's notifications to that user or to an ADMIN.
func (h *Handler) ListUserNotifications(w http.ResponseWriter, r *http.Request, userID string, params ListUserNotificationsParams) {
	caller, ok := authenticate(r, h.secret)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "sign in to continue"})
		return
	}
	if userID != caller.userID && !caller.admin {
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "not allowed to read these notifications"})
		return
	}
	events, err := h.events.ForUser(r.Context(), userID, boundedLimit(params.Limit))
	writeEvents(w, events, err)
}

func writeEvents(w http.ResponseWriter, events []*consumer.TransactionEvent, err error) {
	if err != nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "notification storage unavailable"})
		return
	}
	if events == nil {
		events = []*consumer.TransactionEvent{}
	}
	writeJSON(w, http.StatusOK, events)
}

type caller struct {
	userID string
	admin  bool
}

func customerID(r *http.Request, secret []byte) (string, bool) {
	c, ok := authenticate(r, secret)
	return c.userID, ok
}

// authenticate validates the bearer JWT like the other Go services (HS256 with JWT_SECRET, exp
// required, numeric userId claim). user-service puts roles in a comma-separated "roles" claim.
func authenticate(r *http.Request, secret []byte) (caller, bool) {
	scheme, token, ok := strings.Cut(r.Header.Get("Authorization"), " ")
	if !ok || !strings.EqualFold(scheme, "Bearer") || token == "" || len(secret) == 0 {
		return caller{}, false
	}
	claims := jwt.MapClaims{}
	_, err := jwt.ParseWithClaims(token, claims, func(*jwt.Token) (any, error) {
		return secret, nil
	}, jwt.WithValidMethods([]string{"HS256"}), jwt.WithExpirationRequired())
	if err != nil {
		return caller{}, false
	}
	id, err := strconv.ParseInt(fmt.Sprint(claims["userId"]), 10, 64)
	if err != nil || id < 1 {
		return caller{}, false
	}
	return caller{userID: strconv.FormatInt(id, 10), admin: hasAdmin(claims["roles"])}, true
}

func hasAdmin(raw any) bool {
	var roles []string
	switch value := raw.(type) {
	case string:
		roles = strings.Split(value, ",")
	case []any:
		for _, role := range value {
			if s, ok := role.(string); ok {
				roles = append(roles, s)
			}
		}
	}
	for _, role := range roles {
		role = strings.ToUpper(strings.TrimSpace(role))
		if role == "ADMIN" || role == "ROLE_ADMIN" {
			return true
		}
	}
	return false
}

func boundedLimit(limit *Limit) int {
	if limit == nil || *limit <= 0 {
		return defaultLimit
	}
	return min(*limit, 1000)
}

func readIDs(r *http.Request) ([]string, bool) {
	if r.Body == nil || r.ContentLength == 0 {
		return nil, false
	}
	var body MarkReadRequest
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&body); err != nil {
		return nil, true
	}
	if body.Ids == nil {
		return nil, false
	}
	if len(*body.Ids) > 100 {
		return nil, true
	}
	for _, id := range *body.Ids {
		if id == "" || len(id) > 200 {
			return nil, true
		}
	}
	return *body.Ids, false
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}
