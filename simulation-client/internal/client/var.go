package client

import (
	"crypto/rand"
	"encoding/json"
	"fmt"
	mathrand "math/rand/v2"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
)

// Var is a request value that must differ when a recording is replayed: an id the bank handed
// out, a username, an idempotency key, a date, a credential. The live run sends Value; the
// recording keeps the template, so nothing has to be guessed at replay time and no credential
// is ever written to disk.
type Var struct {
	value    any
	template string
}

func (v Var) String() string               { return fmt.Sprint(v.value) }
func (v Var) MarshalJSON() ([]byte, error) { return json.Marshal(v.value) }
func (v Var) IsZero() bool                 { return v.template == "" }

// Username returns a new unique username.
func Username() Var {
	name := "sim-" + strings.ToLower(rand.Text()[:14])
	return Var{name, "${user:" + name + "}"}
}

// UUID returns a new idempotency key or client-chosen id.
func UUID() Var {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6], b[8] = b[6]&0x0f|0x40, b[8]&0x3f|0x80
	id := fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
	return Var{id, "${uuid:" + id + "}"}
}

// BillReference returns a new BPAY customer reference: digits ending in a Mod 10 check digit.
func BillReference() Var {
	digits := strconv.Itoa(100_000_000 + mathrand.IntN(900_000_000))
	sum := 0
	for i := range digits {
		d := int(digits[len(digits)-1-i] - '0')
		if i%2 == 0 { // the check digit takes the last place, so doubling starts beside it
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	reference := digits + strconv.Itoa((10-sum%10)%10)
	return Var{reference, "${bill:" + reference + "}"}
}

// Credential is a value from the configuration, recorded by name only.
func Credential(name, value string) Var { return Var{value, "${credential:" + name + "}"} }

// Literal is a value a replay sends unchanged.
func Literal(value string) Var { return Var{value, value} }

// Date is today plus days in the bank's time zone, as YYYY-MM-DD.
func Date(days int) Var {
	return Var{dateIn(days), "${date:" + strconv.Itoa(days) + "}"}
}

// Instant is now plus d, in RFC 3339 UTC.
func Instant(d time.Duration) Var {
	return Var{instantIn(d), "${instant:" + d.String() + "}"}
}

// Sprintf formats Vars into a string that is still replayable. Only %s verbs are supported.
func Sprintf(format string, args ...Var) Var {
	values, templates := make([]any, len(args)), make([]any, len(args))
	for i, arg := range args {
		values[i], templates[i] = arg.String(), arg.template
	}
	return Var{fmt.Sprintf(format, values...), fmt.Sprintf(format, templates...)}
}

var bankZone = func() *time.Location {
	zone, err := time.LoadLocation("Australia/Sydney")
	if err != nil {
		panic(err) // the time/tzdata import in session.go embeds the zone
	}
	return zone
}()

func dateIn(days int) string {
	return time.Now().In(bankZone).AddDate(0, 0, days).Format(time.DateOnly)
}
func instantIn(d time.Duration) string {
	return time.Now().Add(d).UTC().Format(time.RFC3339)
}

// split returns the values to send and the templates to record for v.
func split(v any) (value, template any) {
	switch v := v.(type) {
	case Var:
		return v.value, v.template
	case map[string]any:
		values, templates := make(map[string]any, len(v)), make(map[string]any, len(v))
		for key, item := range v {
			values[key], templates[key] = split(item)
		}
		return values, templates
	case []any:
		values, templates := make([]any, len(v)), make([]any, len(v))
		for i, item := range v {
			values[i], templates[i] = split(item)
		}
		return values, templates
	default:
		return v, v
	}
}

// References returns the recorded requests whose responses entry's templates need.
func References(entry recording.HTTP) []int64 {
	text, err := json.Marshal([]any{entry.Path, entry.Query, entry.Headers, entry.Body, entry.Until})
	if err != nil {
		return nil // the entry came from JSON, so it encodes
	}
	var out []int64
	for _, match := range placeholder.FindAllStringSubmatch(string(text), -1) {
		if seq, _, ok := strings.Cut(match[2], ":"); ok && match[1] == "ref" {
			if n, err := strconv.ParseInt(seq, 10, 64); err == nil {
				out = append(out, n)
			}
		}
	}
	return out
}

func splitStrings(m map[string]any) (values, templates map[string]string) {
	if len(m) == 0 {
		return nil, nil
	}
	values, templates = make(map[string]string, len(m)), make(map[string]string, len(m))
	for key, item := range m {
		value, template := split(item)
		values[key], templates[key] = fmt.Sprint(value), fmt.Sprint(template)
	}
	return values, templates
}

var placeholder = regexp.MustCompile(`\$\{(ref|user|uuid|bill|credential|date|instant):([^}]*)\}`)

// Resolver turns recorded templates back into values for a new run.
type Resolver struct {
	Credentials map[string]string

	mu        sync.Mutex
	fresh     map[string]string
	responses map[int64]any
}

func NewResolver(credentials map[string]string) *Resolver {
	return &Resolver{Credentials: credentials, fresh: map[string]string{}, responses: map[int64]any{}}
}

// Saw stores the replayed response of recorded request seq, for later references to it.
func (r *Resolver) Saw(seq int64, response any) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.responses[seq] = response
}

// Resolve replaces every template in v. A string that is a single template takes the type of the
// value it refers to, so a numeric id stays a number.
func (r *Resolver) Resolve(v any) (any, error) {
	switch v := v.(type) {
	case string:
		if loc := placeholder.FindStringIndex(v); loc != nil && loc[0] == 0 && loc[1] == len(v) {
			return r.lookup(placeholder.FindStringSubmatch(v))
		}
		var failed error
		out := placeholder.ReplaceAllStringFunc(v, func(match string) string {
			value, err := r.lookup(placeholder.FindStringSubmatch(match))
			if err != nil {
				failed = err
			}
			return fmt.Sprint(value)
		})
		return out, failed
	case map[string]any:
		out := make(map[string]any, len(v))
		for key, item := range v {
			resolved, err := r.Resolve(item)
			if err != nil {
				return nil, fmt.Errorf("%s: %w", key, err)
			}
			out[key] = resolved
		}
		return out, nil
	case []any:
		out := make([]any, len(v))
		for i, item := range v {
			resolved, err := r.Resolve(item)
			if err != nil {
				return nil, fmt.Errorf("[%d]: %w", i, err)
			}
			out[i] = resolved
		}
		return out, nil
	default:
		return v, nil
	}
}

func (r *Resolver) resolveStrings(m map[string]string) (map[string]string, error) {
	out := make(map[string]string, len(m))
	for key, item := range m {
		value, err := r.Resolve(item)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", key, err)
		}
		out[key] = fmt.Sprint(value)
	}
	return out, nil
}

func (r *Resolver) lookup(match []string) (any, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	kind, arg := match[1], match[2]
	switch kind {
	case "ref":
		seqText, path, _ := strings.Cut(arg, ":")
		seq, err := strconv.ParseInt(seqText, 10, 64)
		if err != nil {
			return nil, fmt.Errorf("bad reference %q", match[0])
		}
		if value, ok := Lookup(r.responses[seq], path); ok {
			return value, nil
		}
		return nil, fmt.Errorf("the replayed response to request %d has no %q", seq, path)
	case "user", "uuid", "bill":
		if _, ok := r.fresh[arg]; !ok {
			r.fresh[arg] = map[string]func() Var{"user": Username, "uuid": UUID, "bill": BillReference}[kind]().String()
		}
		return r.fresh[arg], nil
	case "credential":
		if value := r.Credentials[arg]; value != "" {
			return value, nil
		}
		return nil, fmt.Errorf("credential %s is not configured", arg)
	case "date":
		days, err := strconv.Atoi(arg)
		return dateIn(days), err
	default: // instant
		d, err := time.ParseDuration(arg)
		return instantIn(d), err
	}
}

// Lookup reads a dotted path such as "items.0.id" from decoded JSON.
func Lookup(v any, path string) (any, bool) {
	if path == "" {
		return v, v != nil
	}
	for part := range strings.SplitSeq(path, ".") {
		switch node := v.(type) {
		case map[string]any:
			next, ok := node[part]
			if !ok {
				return nil, false
			}
			v = next
		case []any:
			i, err := strconv.Atoi(part)
			if err != nil || i < 0 || i >= len(node) {
				return nil, false
			}
			v = node[i]
		default:
			return nil, false
		}
	}
	return v, v != nil
}
