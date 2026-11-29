package integration

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// The gateway checks talk to the API gateway directly (MICROSVC_GATEWAY, exported by run.sh for
// every scenario except ai and disputes) and to the frontend proxy that sits in front of it.

// defaultJWTSecret is the development signing key that docker-compose.yml gives the gateway.
// MICROSVC_JWT_SECRET overrides it. The authentication check first proves the key by sending a
// freshly signed, unexpired token through the gateway, so a wrong key fails loudly instead of
// passing the expired-token case for the wrong reason.
const defaultJWTSecret = "banking-app-super-secret-key-change-this-in-production-256-bit"

// Limits configured in GatewayConfig.redisRateLimiter: RedisRateLimiter(10, 20, 1).
const (
	gatewayReplenishRate = "10"
	gatewayBurstCapacity = "20"
	burstRequests        = 60
	burstRounds          = 3
)

func gatewayBase() (string, error) {
	base := os.Getenv("MICROSVC_GATEWAY")
	if base == "" {
		return "", fmt.Errorf("MICROSVC_GATEWAY is not set")
	}
	return base, nil
}

func gatewayJWTSecret() string {
	if secret := os.Getenv("MICROSVC_JWT_SECRET"); secret != "" {
		return secret
	}
	return defaultJWTSecret
}

type edgeResponse struct {
	Status int
	Header http.Header
	Body   []byte
}

// edgeGet sends one GET with exactly the supplied headers. Each header may carry several values.
func edgeGet(ctx context.Context, base, path string, headers map[string][]string) (edgeResponse, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+path, nil)
	if err != nil {
		return edgeResponse{}, fmt.Errorf("build GET %s request", path)
	}
	return edgeSend(req, headers)
}

func edgePost(ctx context.Context, base, path string, body []byte, headers map[string][]string) (edgeResponse, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+path, bytes.NewReader(body))
	if err != nil {
		return edgeResponse{}, fmt.Errorf("build POST %s request", path)
	}
	req.Header.Set("Content-Type", "application/json")
	return edgeSend(req, headers)
}

func edgeSend(req *http.Request, headers map[string][]string) (edgeResponse, error) {
	for name, values := range headers {
		for _, value := range values {
			req.Header.Add(name, value)
		}
	}
	res, err := apiClient.Do(req)
	if err != nil {
		return edgeResponse{}, fmt.Errorf("%s %s request failed", req.Method, req.URL.Path)
	}
	defer res.Body.Close()
	const maxBody = 1 << 20
	data, err := io.ReadAll(io.LimitReader(res.Body, maxBody+1))
	if err != nil || len(data) > maxBody {
		return edgeResponse{}, fmt.Errorf("read %s response", req.URL.Path)
	}
	return edgeResponse{Status: res.StatusCode, Header: res.Header, Body: data}, nil
}

func bearerHeader(token string) map[string][]string {
	return map[string][]string{"Authorization": {"Bearer " + token}}
}

// unauthenticatedBody reports whether the body is exactly the movements error contract.
func unauthenticatedBody(res edgeResponse) bool {
	var body map[string]string
	return json.Unmarshal(res.Body, &body) == nil && len(body) == 1 && body["code"] == "UNAUTHENTICATED"
}

func b64(data []byte) string { return base64.RawURLEncoding.EncodeToString(data) }

func decodeSegment(segment string) (map[string]any, error) {
	raw, err := base64.RawURLEncoding.DecodeString(segment)
	if err != nil {
		return nil, err
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	var decoded map[string]any
	if err := decoder.Decode(&decoded); err != nil {
		return nil, err
	}
	return decoded, nil
}

// splitJWT returns the header and claims of a compact JWT and its three raw segments.
func splitJWT(token string) (header, claims map[string]any, segments []string, err error) {
	segments = strings.Split(token, ".")
	if len(segments) != 3 {
		return nil, nil, nil, fmt.Errorf("login token is not a compact JWT")
	}
	if header, err = decodeSegment(segments[0]); err != nil {
		return nil, nil, nil, fmt.Errorf("decode login token header")
	}
	if claims, err = decodeSegment(segments[1]); err != nil {
		return nil, nil, nil, fmt.Errorf("decode login token claims")
	}
	return header, claims, segments, nil
}

func encodeSegment(value map[string]any) string {
	raw, _ := json.Marshal(value)
	return b64(raw)
}

// signJWT signs the segments with HMAC-SHA256, the algorithm user-service uses.
func signJWT(secret string, header, claims map[string]any) string {
	signing := encodeSegment(header) + "." + encodeSegment(claims)
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(signing))
	return signing + "." + b64(mac.Sum(nil))
}

func withClaim(claims map[string]any, name string, value any) map[string]any {
	copied := make(map[string]any, len(claims)+1)
	for key, existing := range claims {
		copied[key] = existing
	}
	copied[name] = value
	return copied
}

// userIDClaim reads the userId claim the gateway forwards (user-service issues it as a string).
func userIDClaim(claims map[string]any) (int64, error) {
	switch value := claims["userId"].(type) {
	case string:
		return strconv.ParseInt(value, 10, 64)
	case json.Number:
		return value.Int64()
	}
	return 0, fmt.Errorf("login token has no userId claim")
}

func (a *Activities) AssertGatewayAuthentication(ctx context.Context, input Input) (BoundaryEvidence, error) {
	gateway, err := gatewayBase()
	if err != nil {
		return BoundaryEvidence{}, err
	}
	token, err := a.login(ctx, input)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	header, claims, segments, err := splitJWT(token)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	now := time.Now().Unix()
	secret := gatewayJWTSecret()

	// Proves both that the protected route works and that the harness key is the gateway key.
	const protected = "/api/v1/accounts"
	for _, valid := range []struct{ name, token string }{
		{"login token", token},
		{"re-signed token", signJWT(secret, header, withClaim(claims, "exp", now+300))},
	} {
		res, err := edgeGet(ctx, gateway, protected, bearerHeader(valid.token))
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if res.Status != http.StatusOK {
			return BoundaryEvidence{}, fmt.Errorf("gateway rejected the %s with %d; check MICROSVC_JWT_SECRET", valid.name, res.Status)
		}
	}

	otherID, err := userIDClaim(claims)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	tampered := withClaim(claims, "userId", strconv.FormatInt(otherID+1, 10))
	noneHeader := map[string]any{"alg": "none", "typ": "JWT"}
	rejected := []struct {
		name    string
		headers map[string][]string
	}{
		{"missing Authorization header", nil},
		{"Authorization without a token", map[string][]string{"Authorization": {"Bearer"}}},
		{"non-Bearer scheme", map[string][]string{"Authorization": {"Basic dXNlcjpwYXNz"}}},
		{"opaque token", bearerHeader("not-a-jwt")},
		{"three garbage segments", bearerHeader("a.b.c")},
		{"unsigned alg none token", bearerHeader(encodeSegment(noneHeader) + "." + segments[1] + ".")},
		{"payload changed after signing", bearerHeader(segments[0] + "." + encodeSegment(tampered) + "." + segments[2])},
		{"signed with another key", bearerHeader(signJWT("not-the-gateway-key-"+rand.Text(), header, claims))},
		{"expired token", bearerHeader(signJWT(secret, header, withClaim(withClaim(claims, "iat", now-7200), "exp", now-3600)))},
	}
	for _, scenario := range rejected {
		res, err := edgeGet(ctx, gateway, protected, scenario.headers)
		if err != nil {
			return BoundaryEvidence{}, err
		}
		// AuthenticationFilter.unauthorized completes ordinary routes without a body.
		if res.Status != http.StatusUnauthorized || len(res.Body) != 0 {
			return BoundaryEvidence{}, fmt.Errorf("gateway %s returned %d with %d body bytes, expected an empty 401", scenario.name, res.Status, len(res.Body))
		}
	}

	// RouterValidator matches public endpoints by normalised path, not by substring.
	crafted, err := edgeGet(ctx, gateway, "/api/v1/accounts/1/api/v1/users/login", nil)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if crafted.Status != http.StatusUnauthorized {
		return BoundaryEvidence{}, fmt.Errorf("crafted public-looking path returned %d, expected 401", crafted.Status)
	}
	public, err := edgeGet(ctx, gateway, "/api/v1/users/check-username?username="+input.User+"free", nil)
	if err != nil || public.Status != http.StatusOK {
		return BoundaryEvidence{}, fmt.Errorf("public endpoint must stay reachable without a token")
	}

	// Movements routes use the JSON error contract instead of an empty body.
	movement := "/api/v1/movements/00000000-0000-4000-8000-000000000000"
	expired := bearerHeader(signJWT(secret, header, withClaim(claims, "exp", now-3600)))
	for _, scenario := range []struct {
		name    string
		headers map[string][]string
	}{
		{"no credentials", nil},
		{"opaque token", bearerHeader("not-a-jwt")},
		{"expired token", expired},
	} {
		res, err := edgeGet(ctx, gateway, movement, scenario.headers)
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if res.Status != http.StatusUnauthorized || !unauthenticatedBody(res) ||
			!strings.HasPrefix(res.Header.Get("Content-Type"), "application/json") {
			return BoundaryEvidence{}, fmt.Errorf("gateway movements route with %s did not return the UNAUTHENTICATED contract", scenario.name)
		}
	}
	submitted, err := edgePost(ctx, gateway, "/api/v1/movements", []byte("{}"), nil)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if submitted.Status != http.StatusUnauthorized || !unauthenticatedBody(submitted) {
		return BoundaryEvidence{}, fmt.Errorf("gateway movement submission without credentials did not return the UNAUTHENTICATED contract")
	}

	// The frontend proxy: it answers a missing header itself and forwards the gateway's 401 otherwise.
	for _, scenario := range []struct {
		name    string
		headers map[string][]string
	}{
		{"no credentials", nil},
		{"expired token", expired},
	} {
		res, err := edgeGet(ctx, a.Frontend, movement, scenario.headers)
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if res.Status != http.StatusUnauthorized || !unauthenticatedBody(res) {
			return BoundaryEvidence{}, fmt.Errorf("frontend movements route with %s did not return the UNAUTHENTICATED contract", scenario.name)
		}
	}
	badFrontend, err := edgeGet(ctx, a.Frontend, "/api/v1/accounts/1", bearerHeader("not-a-jwt"))
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if badFrontend.Status != http.StatusUnauthorized {
		return BoundaryEvidence{}, unexpectedStatus(http.MethodGet, "/api/v1/accounts/1", badFrontend.Status, http.StatusUnauthorized)
	}
	return BoundaryEvidence{"Gateway authentication",
		"missing, malformed, unsigned, tampered, wrongly signed and expired tokens rejected with 401 while valid tokens pass",
		fmt.Sprintf("%d rejected credentials returned an empty 401 on accounts; movements returned {\"code\":\"UNAUTHENTICATED\"} on the gateway and frontend; a crafted public-looking path stayed protected", len(rejected))}, nil
}

// AssertGatewayIdentityBoundary checks that a client-supplied X-User-Id cannot change whose data a
// request reads. The gateway overwrites the header from the JWT and the accounts service
// re-validates the JWT, so a foreign account stays an empty 404.
func (a *Activities) AssertGatewayIdentityBoundary(ctx context.Context, input Input, foreignAccountID int64) (BoundaryEvidence, error) {
	gateway, err := gatewayBase()
	if err != nil {
		return BoundaryEvidence{}, err
	}
	attacker, err := a.login(ctx, input)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	owner, err := a.login(ctx, Input{User: input.User + "b"})
	if err != nil {
		return BoundaryEvidence{}, err
	}
	_, ownerClaims, _, err := splitJWT(owner)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	ownerID, err := userIDClaim(ownerClaims)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	victim := strconv.FormatInt(ownerID, 10)
	detail := fmt.Sprintf("/api/v1/accounts/%d", foreignAccountID)

	control, err := edgeGet(ctx, gateway, detail, bearerHeader(owner))
	if err != nil {
		return BoundaryEvidence{}, err
	}
	var account struct{ ID, UserID int64 }
	if control.Status != http.StatusOK || json.Unmarshal(control.Body, &account) != nil ||
		account.ID != foreignAccountID || account.UserID != ownerID {
		return BoundaryEvidence{}, fmt.Errorf("owner could not read the control account through the gateway (HTTP %d)", control.Status)
	}
	attackerAuth := bearerHeader(attacker)
	spoofed := func(values ...string) map[string][]string {
		return map[string][]string{"Authorization": attackerAuth["Authorization"], "X-User-Id": values}
	}
	for _, scenario := range []struct {
		name    string
		headers map[string][]string
	}{
		{"own token", attackerAuth},
		{"X-User-Id of the owner", spoofed(victim)},
		{"two X-User-Id values", spoofed(victim, victim)},
	} {
		res, err := edgeGet(ctx, gateway, detail, scenario.headers)
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if res.Status != http.StatusNotFound || len(res.Body) != 0 {
			return BoundaryEvidence{}, fmt.Errorf("foreign account with %s returned %d with %d body bytes, expected an empty 404", scenario.name, res.Status, len(res.Body))
		}
	}
	// The header alone never authenticates a caller.
	anonymous, err := edgeGet(ctx, gateway, detail, map[string][]string{"X-User-Id": {victim}})
	if err != nil {
		return BoundaryEvidence{}, err
	}
	if anonymous.Status != http.StatusUnauthorized {
		return BoundaryEvidence{}, fmt.Errorf("X-User-Id without a token returned %d, expected 401", anonymous.Status)
	}
	return BoundaryEvidence{"Gateway identity",
		"a spoofed X-User-Id cannot expose another user's account",
		"owner read the account; the same account stayed an empty HTTP 404 for another user with and without spoofed X-User-Id headers; the header alone returned 401"}, nil
}

type burstResult struct {
	status int
	header http.Header
	err    error
}

// AssertGatewayRateLimit exceeds the per-user token bucket (replenish 10/s, burst 20) on the
// accounts route. Each request carries a different spoofed X-User-Id: the gateway keys the bucket
// on the id it derives from the JWT, so rotating the header must not evade the limit.
// The user-service route has no limiter (GatewayConfig applies requestRateLimiter only through
// protectedRoute), so a protected accounts read is used.
func (a *Activities) AssertGatewayRateLimit(ctx context.Context, input Input) (BoundaryEvidence, error) {
	gateway, err := gatewayBase()
	if err != nil {
		return BoundaryEvidence{}, err
	}
	token, err := a.login(ctx, input)
	if err != nil {
		return BoundaryEvidence{}, err
	}
	const path = "/api/v1/accounts"
	var ok, throttled, total int
	var limited http.Header
	for round := 0; round < burstRounds && throttled == 0; round++ {
		results := make([]burstResult, burstRequests)
		var wait sync.WaitGroup
		for index := range results {
			wait.Add(1)
			go func() {
				defer wait.Done()
				res, err := edgeGet(ctx, gateway, path, map[string][]string{
					"Authorization": {"Bearer " + token},
					"X-User-Id":     {"spoof-" + rand.Text()},
				})
				results[index] = burstResult{status: res.Status, header: res.Header, err: err}
			}()
		}
		wait.Wait()
		for _, result := range results {
			total++
			switch {
			case result.err != nil:
				return BoundaryEvidence{}, result.err
			case result.status >= 500:
				return BoundaryEvidence{}, fmt.Errorf("burst on %s returned %d; throttling must never surface as a server error", path, result.status)
			case result.status == http.StatusOK:
				ok++
			case result.status == http.StatusTooManyRequests:
				throttled++
				limited = result.header
			default:
				return BoundaryEvidence{}, fmt.Errorf("burst on %s returned unexpected status %d", path, result.status)
			}
		}
	}
	if throttled == 0 {
		return BoundaryEvidence{}, fmt.Errorf("%d concurrent requests on %s were never throttled", total, path)
	}
	if limited.Get("X-RateLimit-Burst-Capacity") != gatewayBurstCapacity || limited.Get("X-RateLimit-Replenish-Rate") != gatewayReplenishRate {
		return BoundaryEvidence{}, fmt.Errorf("throttled response did not advertise the configured limit (burst %q, rate %q)",
			limited.Get("X-RateLimit-Burst-Capacity"), limited.Get("X-RateLimit-Replenish-Rate"))
	}
	// The bucket refills at 10 tokens per second, so reads must succeed again within a few seconds.
	recovered := false
	for range 12 {
		select {
		case <-ctx.Done():
			return BoundaryEvidence{}, ctx.Err()
		case <-time.After(500 * time.Millisecond):
		}
		res, err := edgeGet(ctx, gateway, path, bearerHeader(token))
		if err != nil {
			return BoundaryEvidence{}, err
		}
		if res.Status >= 500 {
			return BoundaryEvidence{}, fmt.Errorf("read after the burst returned %d", res.Status)
		}
		if res.Status == http.StatusOK {
			recovered = true
			break
		}
	}
	if !recovered {
		return BoundaryEvidence{}, fmt.Errorf("reads did not recover after the token bucket refilled")
	}
	return BoundaryEvidence{"Gateway rate limit",
		fmt.Sprintf("a burst above %s requests per user yields HTTP 429 and no 5xx", gatewayBurstCapacity),
		fmt.Sprintf("%d concurrent reads: %d succeeded, %d returned 429 with the configured limit headers, none returned 5xx, and reads recovered", total, ok, throttled)}, nil
}
