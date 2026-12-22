// Package client talks to the bank the way a browser, a partner or an operator does, and records
// what it did in a form that can be replayed.
package client

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math/rand/v2"
	"mime/multipart"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
	_ "time/tzdata" // dates are in the bank's zone, and the image has no zoneinfo

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/telemetry"
)

// Encodings of Call.Body. JSON is the default.
const (
	Form      = "form"
	Multipart = "multipart"
	XML       = "xml"
)

// uploadField is the multipart field sent as a file.
const uploadField = "file"

// accessCookie is the frontend's session cookie. Its value is the access token, which is what
// requests that bypass the frontend need.
const accessCookie = "auth_token"

// rateLimitPatience is how much waiting for a rate limit does not count as failed attempts.
const rateLimitPatience = 2 * time.Minute

const maxResponse = 16 << 20

// Call is one request. Path, Query, Headers and Body may contain Vars at any depth.
type Call struct {
	Path     map[string]any
	Query    map[string]any
	Headers  map[string]any
	Encoding string
	Body     any
	// Want lists the acceptable statuses. Empty means any 2xx.
	Want []int
}

// Response is a decoded reply.
type Response struct {
	Status int
	Header http.Header
	Raw    []byte
	JSON   any
	seq    int64
}

// Get reads a dotted path from the JSON body as a string; a missing value is "".
func (r *Response) Get(path string) string {
	if v, ok := Lookup(r.JSON, path); ok {
		return fmt.Sprint(v)
	}
	return ""
}

// List reads an array. The empty path is the whole body.
func (r *Response) List(path string) []any {
	v, _ := Lookup(r.JSON, path)
	list, _ := v.([]any)
	return list
}

// Ref reads a value for use in a later request. A replay uses its own response's value instead.
func (r *Response) Ref(path string) Var {
	v, _ := Lookup(r.JSON, path)
	return Var{v, fmt.Sprintf("${ref:%d:%s}", r.seq, path)}
}

// StatusError is a reply whose status the caller did not accept.
type StatusError struct {
	Operation string
	Status    int
	Want      []int
	Body      string
}

func (e *StatusError) Error() string {
	want := "2xx"
	if len(e.Want) > 0 {
		want = strings.Trim(fmt.Sprint(e.Want), "[]")
	}
	return fmt.Sprintf("%s: got %d, want %s: %s", e.Operation, e.Status, want, e.Body)
}

// NotConfiguredError means the environment has no URL for the operation's target.
type NotConfiguredError struct{ Setting string }

func (e *NotConfiguredError) Error() string { return e.Setting + " is not set" }

// Client is shared by every session.
type Client struct {
	targets   map[string]string
	transport http.RoundTripper
	timeout   time.Duration
	retries   int
	recorder  *recording.Writer
	stats     *telemetry.Stats
	seq       atomic.Int64
	sessions  atomic.Int64
	groups    atomic.Int64
	// Pace runs before each request; continuous traffic uses it for think time.
	Pace func(context.Context)
}

func New(cfg config.Config, stats *telemetry.Stats, recorder *recording.Writer) (*Client, error) {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.MaxIdleConnsPerHost = 64
	if cfg.TLS.CA != "" {
		tlsConfig, err := clientTLS(cfg.TLS)
		if err != nil {
			return nil, err
		}
		transport.TLSClientConfig = tlsConfig
	}
	return &Client{targets: cfg.Targets, transport: otelhttp.NewTransport(transport), timeout: cfg.Timeout,
		retries: cfg.Retries, recorder: recorder, stats: stats}, nil
}

func clientTLS(files config.TLS) (*tls.Config, error) {
	ca, err := os.ReadFile(files.CA)
	if err != nil {
		return nil, fmt.Errorf("MTLS_CA: %w", err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(ca) {
		return nil, errors.New("MTLS_CA has no certificates")
	}
	cert, err := tls.LoadX509KeyPair(files.Cert, files.Key)
	if err != nil {
		return nil, fmt.Errorf("MTLS_CERT, MTLS_KEY: %w", err)
	}
	return &tls.Config{RootCAs: pool, Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS13}, nil
}

// Session is one browser: its own cookies, and so its own login.
type Session struct {
	Name   string
	client *Client
	http   *http.Client
}

func (c *Client) Session(role string) *Session {
	return c.NamedSession(fmt.Sprintf("%s-%d", role, c.sessions.Add(1)))
}

func (c *Client) NamedSession(name string) *Session {
	jar, _ := cookiejar.New(nil) // only fails for a bad public suffix list, and there is none
	return &Session{Name: name, client: c, http: &http.Client{
		Jar: jar, Transport: c.transport, Timeout: c.timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
}

// Configured reports whether the target has a URL.
func (c *Client) Configured(target Target) bool { return c.targets[string(target)] != "" }

// Do sends one request.
func (s *Session) Do(ctx context.Context, operation string, call Call) (*Response, error) {
	return s.do(ctx, operation, call, nil, nil)
}

type groupKey struct{}

// Group marks the requests sent with the returned context as one sequence, which a replay keeps
// in order. Different groups may overlap, as they did when they were recorded.
func (c *Client) Group(ctx context.Context) context.Context {
	return context.WithValue(ctx, groupKey{}, c.groups.Add(1))
}

// Poll repeats a read until path in the response is one of values (or has any value, when none
// are given) or the wait runs out.
func (s *Session) Poll(ctx context.Context, operation string, call Call, wait time.Duration, path string, values ...any) (*Response, error) {
	ctx, cancel := context.WithTimeout(ctx, wait)
	defer cancel()
	until, recorded := &recording.Condition{Path: path}, &recording.Condition{Path: path}
	for _, item := range values {
		value, template := split(item)
		until.Values = append(until.Values, fmt.Sprint(value))
		recorded.Values = append(recorded.Values, fmt.Sprint(template))
	}
	return s.do(ctx, operation, call, until, recorded)
}

func (s *Session) do(ctx context.Context, operation string, call Call, until, recorded *recording.Condition) (*Response, error) {
	if s.client.Pace != nil {
		s.client.Pace(ctx)
	}
	entry := recording.HTTP{Session: s.Name, Operation: operation, Encoding: call.Encoding, Until: recorded}
	req := request{operation: operation, encoding: call.Encoding}
	req.path, entry.Path = splitStrings(call.Path)
	req.query, entry.Query = splitStrings(call.Query)
	req.headers, entry.Headers = splitStrings(call.Headers)
	req.body, entry.Body = split(call.Body)

	started := time.Now()
	response, err := s.sendUntil(ctx, req, until)
	if response == nil {
		return nil, err
	}
	response.seq = s.client.seq.Add(1)
	if s.client.recorder != nil {
		entry.Seq, entry.Status, entry.Response = response.seq, response.Status, response.JSON
		entry.Group, _ = ctx.Value(groupKey{}).(int64)
		s.client.recorder.HTTP(entry, started)
	}
	if err != nil {
		return response, err
	}
	if !accepted(response.Status, call.Want) {
		return response, &StatusError{operation, response.Status, call.Want, excerpt(response.Raw)}
	}
	return response, nil
}

// Replay sends a recorded request with its templates resolved for this run.
func (s *Session) Replay(ctx context.Context, entry recording.HTTP, resolver *Resolver, wait time.Duration) (*Response, error) {
	req := request{operation: entry.Operation, encoding: entry.Encoding}
	var err error
	if req.path, err = resolver.resolveStrings(entry.Path); err != nil {
		return nil, fmt.Errorf("path: %w", err)
	}
	if req.query, err = resolver.resolveStrings(entry.Query); err != nil {
		return nil, fmt.Errorf("query: %w", err)
	}
	if req.headers, err = resolver.resolveStrings(entry.Headers); err != nil {
		return nil, fmt.Errorf("headers: %w", err)
	}
	if req.body, err = resolver.Resolve(entry.Body); err != nil {
		return nil, fmt.Errorf("body: %w", err)
	}
	until := entry.Until
	if until != nil {
		resolved := recording.Condition{Path: until.Path}
		for _, item := range until.Values {
			value, err := resolver.Resolve(item)
			if err != nil {
				return nil, fmt.Errorf("until: %w", err)
			}
			resolved.Values = append(resolved.Values, fmt.Sprint(value))
		}
		until = &resolved
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, wait)
		defer cancel()
	}
	response, err := s.sendUntil(ctx, req, until)
	if response != nil {
		resolver.Saw(entry.Seq, response.JSON)
	}
	return response, err
}

// met reports whether the condition holds for a decoded response.
func met(c recording.Condition, body any) bool {
	value, ok := Lookup(body, c.Path)
	if !ok {
		return false
	}
	if len(c.Values) > 0 {
		return slices.Contains(c.Values, fmt.Sprint(value))
	}
	if list, isList := value.([]any); isList {
		return len(list) > 0
	}
	return fmt.Sprint(value) != ""
}

func (s *Session) sendUntil(ctx context.Context, req request, until *recording.Condition) (*Response, error) {
	if until == nil {
		return s.send(ctx, req)
	}
	var last *Response
	for delay := 100 * time.Millisecond; ; delay = min(delay*3/2, 2*time.Second) {
		response, err := s.send(ctx, req)
		if err != nil && ctx.Err() == nil {
			return response, err
		}
		if response != nil {
			last = response
			// What is being waited for may not exist yet, so a 404 is not an answer.
			failed := response.Status >= 400 && response.Status != http.StatusNotFound
			if failed || met(*until, response.JSON) {
				return response, nil
			}
		}
		if !sleep(ctx, delay) {
			state := "no response"
			if last != nil {
				state = excerpt(last.Raw)
			}
			return last, fmt.Errorf("%s: gave up waiting for %s to be %v, last saw %s", req.operation, until.Path, until.Values, state)
		}
	}
}

type request struct {
	operation            string
	path, query, headers map[string]string
	encoding             string
	body                 any
}

func (s *Session) send(ctx context.Context, req request) (*Response, error) {
	op, ok := operationByID[req.operation]
	if !ok {
		return nil, fmt.Errorf("unknown operation %q", req.operation)
	}
	base := s.client.targets[string(op.Target)]
	if base == "" {
		return nil, &NotConfiguredError{string(op.Target)}
	}
	path := op.Path
	for name, value := range req.path {
		path = strings.ReplaceAll(path, "{"+name+"}", url.PathEscape(value))
	}
	if strings.Contains(path, "{") {
		return nil, fmt.Errorf("%s: missing path parameter in %s", op.ID, path)
	}
	target := strings.TrimRight(base, "/") + path
	if len(req.query) > 0 {
		query := url.Values{}
		for name, value := range req.query {
			query.Set(name, value)
		}
		target += "?" + query.Encode()
	}
	body, contentType, err := encode(req.encoding, req.body)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", op.ID, err)
	}

	// A write is repeated after an unclear outcome only when the bank can recognise the repeat.
	repeatable := op.Method == http.MethodGet || req.headers["Idempotency-Key"] != ""
	refreshed, waited := false, time.Duration(0)
	for attempt := 0; ; attempt++ {
		response, err := s.roundTrip(ctx, op, target, contentType, body, req.headers)
		retry := false
		var delay time.Duration
		switch {
		case ctx.Err() != nil:
			return nil, fmt.Errorf("%s: %w", op.ID, ctx.Err())
		case err != nil:
			retry = repeatable
		case response.Status == http.StatusTooManyRequests:
			// The request was refused, not processed. Everyone at one address shares its sign-in
			// allowance, so waiting in line takes more patience than an outage deserves.
			retry, delay = true, retryAfter(response.Header)
			if waited += delay; waited <= rateLimitPatience {
				attempt--
			}
		case response.Status >= 500:
			retry = repeatable
		case response.Status == http.StatusUnauthorized && !refreshed && s.refresh(ctx, op):
			refreshed = true
			continue
		}
		if !retry || attempt >= s.client.retries {
			if err != nil {
				return nil, fmt.Errorf("%s: %w", op.ID, err)
			}
			return response, nil
		}
		if delay == 0 {
			delay = min(200*time.Millisecond<<attempt, 5*time.Second)
		}
		delay += rand.N(delay/4 + 1)
		slog.DebugContext(ctx, "retrying", "operation", op.ID, "attempt", attempt+1, "delay", delay, "error", err)
		if !sleep(ctx, delay) {
			return response, fmt.Errorf("%s: %w", op.ID, ctx.Err())
		}
	}
}

func (s *Session) roundTrip(ctx context.Context, op Operation, target, contentType string, body []byte, headers map[string]string) (*Response, error) {
	httpReq, err := http.NewRequestWithContext(ctx, op.Method, target, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	if contentType != "" {
		httpReq.Header.Set("Content-Type", contentType)
	}
	if op.Target != Frontend {
		if token := s.token(); token != "" {
			httpReq.Header.Set("Authorization", "Bearer "+token)
		}
	}
	for name, value := range headers {
		httpReq.Header.Set(name, value)
	}
	started := time.Now()
	res, err := s.http.Do(httpReq)
	if err != nil {
		s.client.stats.Request(op.ID, 0, time.Since(started))
		return nil, err
	}
	defer res.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(res.Body, maxResponse))
	s.client.stats.Request(op.ID, res.StatusCode, time.Since(started))
	if err != nil {
		return nil, err
	}
	response := &Response{Status: res.StatusCode, Header: res.Header, Raw: raw}
	if strings.Contains(res.Header.Get("Content-Type"), "json") {
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&response.JSON); err != nil && !errors.Is(err, io.EOF) {
			return nil, fmt.Errorf("status %d with invalid JSON: %w", res.StatusCode, err)
		}
	}
	return response, nil
}

// refresh renews an expired login once, as the frontend's own client does.
func (s *Session) refresh(ctx context.Context, op Operation) bool {
	if strings.HasPrefix(op.ID, "users.") && op.ID != "users.getProfile" && op.ID != "users.updateProfile" {
		return false
	}
	refresh := operationByID["users.refresh"]
	target := strings.TrimRight(s.client.targets[string(Frontend)], "/") + refresh.Path
	if u, err := url.Parse(target); err != nil || len(s.http.Jar.Cookies(u)) == 0 {
		return false
	}
	response, err := s.roundTrip(ctx, refresh, target, "", nil, nil)
	return err == nil && response.Status == http.StatusOK
}

func (s *Session) token() string {
	u, err := url.Parse(s.client.targets[string(Frontend)])
	if err != nil {
		return ""
	}
	for _, cookie := range s.http.Jar.Cookies(u) {
		if cookie.Name == accessCookie {
			return cookie.Value
		}
	}
	return ""
}

func encode(encoding string, body any) (data []byte, contentType string, err error) {
	if body == nil {
		return nil, "", nil
	}
	switch encoding {
	case "":
		data, err = json.Marshal(body)
		return data, "application/json", err
	case XML:
		return []byte(fmt.Sprint(body)), "application/xml", nil
	case Form:
		values := url.Values{}
		for name, value := range body.(map[string]any) {
			values.Set(name, fmt.Sprint(value))
		}
		return []byte(values.Encode()), "application/x-www-form-urlencoded", nil
	case Multipart:
		var buf bytes.Buffer
		form := multipart.NewWriter(&buf)
		for name, value := range body.(map[string]any) {
			var part io.Writer
			if name == uploadField {
				header := map[string][]string{
					"Content-Disposition": {fmt.Sprintf(`form-data; name=%q; filename="note.txt"`, name)},
					"Content-Type":        {"text/plain"},
				}
				part, err = form.CreatePart(header)
			} else {
				part, err = form.CreateFormField(name)
			}
			if err != nil {
				return nil, "", err
			}
			if _, err = io.WriteString(part, fmt.Sprint(value)); err != nil {
				return nil, "", err
			}
		}
		err = form.Close() // writes the closing boundary, so it comes before Bytes
		return buf.Bytes(), form.FormDataContentType(), err
	default:
		return nil, "", fmt.Errorf("unknown encoding %q", encoding)
	}
}

func accepted(status int, want []int) bool {
	if len(want) == 0 {
		return status >= 200 && status < 300
	}
	return slices.Contains(want, status)
}

func retryAfter(header http.Header) time.Duration {
	if seconds, err := strconv.Atoi(header.Get("Retry-After")); err == nil && seconds > 0 {
		return min(time.Duration(seconds)*time.Second, time.Minute)
	}
	return time.Second
}

func excerpt(raw []byte) string {
	const limit = 300
	text := strings.TrimSpace(string(raw))
	if len(text) > limit {
		text = text[:limit] + "..."
	}
	return text
}

func sleep(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}
