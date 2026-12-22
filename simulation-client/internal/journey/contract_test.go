package journey

import (
	"go/ast"
	"go/parser"
	"go/token"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"testing"

	"go.yaml.in/yaml/v3"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/config"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/events"
)

const repository = "../../../"

func read(t *testing.T, path string) string {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(raw)
}

func glob(t *testing.T, pattern string) []string {
	t.Helper()
	files, err := filepath.Glob(repository + pattern)
	if err != nil || len(files) == 0 {
		t.Fatalf("no files match %s (%v)", pattern, err)
	}
	return files
}

// contractOperations returns "METHOD path" for each OpenAPI operation and "" for each gRPC method.
func contractOperations(t *testing.T) map[string]string {
	t.Helper()
	out := map[string]string{}
	for _, file := range glob(t, "contracts/openapi/*.yaml") {
		var document struct {
			Paths map[string]map[string]yaml.Node `yaml:"paths"`
		}
		if err := yaml.Unmarshal([]byte(read(t, file)), &document); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		for path, methods := range document.Paths {
			for method, node := range methods {
				if !slices.Contains([]string{"get", "post", "put", "patch", "delete"}, method) {
					continue
				}
				var operation struct {
					ID string `yaml:"operationId"`
				}
				if err := node.Decode(&operation); err != nil || operation.ID == "" {
					t.Fatalf("%s: %s %s has no operationId (%v)", file, method, path, err)
				}
				out[strings.TrimSuffix(filepath.Base(file), ".yaml")+"."+operation.ID] = strings.ToUpper(method) + " " + path
			}
		}
	}
	var protos []string
	err := filepath.WalkDir(repository+"contracts/proto", func(path string, _ fs.DirEntry, err error) error {
		if strings.HasSuffix(path, ".proto") {
			protos = append(protos, path)
		}
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	packageLine := regexp.MustCompile(`(?m)^package ([\w.]+);`)
	serviceBlock := regexp.MustCompile(`(?ms)^service (\w+) \{(.*?)^\}`)
	method := regexp.MustCompile(`\brpc (\w+)`)
	for _, file := range protos {
		source := read(t, file)
		for _, service := range serviceBlock.FindAllStringSubmatch(source, -1) {
			for _, rpc := range method.FindAllStringSubmatch(service[2], -1) {
				out[packageLine.FindStringSubmatch(source)[1]+"."+service[1]+"/"+rpc[1]] = ""
			}
		}
	}
	return out
}

// literals returns the string literals and the events.X names used in this package's journeys.
func literals(t *testing.T) map[string]bool {
	t.Helper()
	out := map[string]bool{}
	for _, name := range []string{"journey.go", "customer.go", "operations.go"} {
		file, err := parser.ParseFile(token.NewFileSet(), name, nil, 0)
		if err != nil {
			t.Fatal(err)
		}
		ast.Inspect(file, func(node ast.Node) bool {
			switch node := node.(type) {
			case *ast.BasicLit:
				if text, err := strconv.Unquote(node.Value); err == nil {
					out[text] = true
				}
			case *ast.SelectorExpr:
				if pkg, ok := node.X.(*ast.Ident); ok && pkg.Name == "events" {
					out["events."+node.Sel.Name] = true
				}
			}
			return true
		})
	}
	return out
}

func TestEveryContractOperationIsSimulated(t *testing.T) {
	contract := contractOperations(t)
	if len(contract) < 100 {
		t.Fatalf("found only %d operations; the contracts were not read", len(contract))
	}
	used := literals(t)
	table := map[string]client.Operation{}
	for _, op := range client.Operations {
		table[op.ID] = op
		if !used[op.ID] {
			t.Errorf("%s is in client.Operations but no journey calls it", op.ID)
		}
		want, known := contract[op.ID]
		if !known {
			t.Errorf("%s is not in contracts/", op.ID)
			continue
		}
		got := op.Contract
		if got == "" {
			got = op.Method + " " + op.Path
		}
		if want != "" && got != want {
			t.Errorf("%s calls %s, the contract says %s", op.ID, got, want)
		}
	}
	for _, id := range slices.Sorted(maps.Keys(contract)) {
		_, called := table[id]
		_, explained := Uncalled[id]
		if called == explained {
			t.Errorf("%s: add it to client.Operations and call it from a journey, or explain it in Uncalled (in one, not both)", id)
		}
	}
	names := map[string]bool{}
	for _, j := range All {
		names[j.Name] = true
	}
	for id, entry := range Uncalled {
		if _, known := contract[id]; !known {
			t.Errorf("Uncalled has %s, which is not in contracts/", id)
		}
		for _, name := range entry.Journeys {
			if !names[name] {
				t.Errorf("Uncalled %s names journey %q, which does not exist", id, name)
			}
		}
	}
}

func TestEveryTopicIsWatched(t *testing.T) {
	table := map[string]string{} // schema file to topic
	for _, row := range regexp.MustCompile("(?m)^\\| `([\\w-]+\\.avsc)` \\| `([\\w.-]+)` \\|").FindAllStringSubmatch(read(t, repository+"contracts/avro/README.md"), -1) {
		table[row[1]] = row[2]
	}
	for _, file := range glob(t, "contracts/avro/*.avsc") {
		topic := table[filepath.Base(file)]
		if topic == "" {
			t.Errorf("contracts/avro/README.md has no topic for %s", filepath.Base(file))
		} else if !slices.Contains(events.Topics, topic) {
			t.Errorf("topic %s is not in events.Topics", topic)
		}
	}
	if len(table) != len(events.Topics) {
		t.Errorf("events.Topics has %d topics, contracts/avro has %d", len(events.Topics), len(table))
	}
	used := literals(t)
	for name, topic := range map[string]string{"TransactionEvents": events.TransactionEvents, "MovementLifecycle": events.MovementLifecycle, "PaymentEvents": events.PaymentEvents} {
		if !used["events."+name] {
			t.Errorf("no journey checks %s", topic)
		}
	}
}

// Requests to the frontend must have a server route there; otherwise they get the 404 page.
func TestFrontendRoutesExist(t *testing.T) {
	type route struct {
		pattern *regexp.Regexp
		source  string
	}
	var routes []route
	root := repository + "frontend/src/app"
	err := filepath.WalkDir(root+"/api", func(path string, _ fs.DirEntry, err error) error {
		if err != nil || filepath.Base(path) != "route.ts" {
			return err
		}
		pattern := regexp.QuoteMeta(strings.TrimPrefix(filepath.ToSlash(filepath.Dir(path)), root))
		pattern = regexp.MustCompile(`/\\\[\\\[\\\.\\\.\\\.\w+\\\]\\\]`).ReplaceAllString(pattern, `(/.+)?`)
		pattern = regexp.MustCompile(`\\\[\\\.\\\.\\\.\w+\\\]`).ReplaceAllString(pattern, `.+`)
		pattern = regexp.MustCompile(`\\\[\w+\\\]`).ReplaceAllString(pattern, `[^/]+`)
		routes = append(routes, route{regexp.MustCompile("^" + pattern + "$"), read(t, path)})
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, op := range client.Operations {
		if op.Target != client.Frontend {
			continue
		}
		method := regexp.MustCompile(`export (async function|function|const) ` + op.Method + `\b`)
		if !slices.ContainsFunc(routes, func(r route) bool { return r.pattern.MatchString(op.Path) && method.MatchString(r.source) }) {
			t.Errorf("%s: the frontend has no route for %s %s", op.ID, op.Method, op.Path)
		}
	}
}

func TestFind(t *testing.T) {
	cfg := config.Config{Disabled: map[string]bool{"statements": true}}
	journeys, err := Find(cfg, nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, j := range journeys {
		if j.OptIn || j.Name == "statements" {
			t.Errorf("%s runs by default", j.Name)
		}
	}
	if named, err := Find(cfg, []string{"end-of-day"}); err != nil || len(named) != 1 {
		t.Errorf("a named opt-in journey was not found: %v", err)
	}
	if _, err := Find(cfg, []string{"nope"}); err == nil {
		t.Error("an unknown journey must be an error")
	}
	seen := map[string]bool{}
	for _, j := range All {
		if seen[j.Name] {
			t.Errorf("two journeys are called %s", j.Name)
		}
		seen[j.Name] = true
	}
}

func TestCheckNamesRejectsUnknownJourneys(t *testing.T) {
	if err := CheckNames(config.Config{Disabled: map[string]bool{"cards": true}, Weights: map[string]int{"money": 2}}); err != nil {
		t.Error(err)
	}
	if CheckNames(config.Config{Disabled: map[string]bool{"card": true}}) == nil {
		t.Error("a misspelled journey was accepted")
	}
}
