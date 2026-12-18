# AGENTS.md

This file is the **single** place for AI coding assistants and other automated agents working in this repository. It is intentionally tool-agnostic (no vendor-specific duplicate instruction files).

## Where to Look

- `README.md`: project overview and development commands
- `architecture.md` and `docs/architecture/`: runtime topology and design decisions
- `plan.md`: remaining work (Phases 10–12) and the testing criteria for it

Read the parts your task touches; each service's `CLAUDE.md` covers its local commands and invariants.

## Repository Scope

Keep application services, deployment assets, and automated application tests in this repository. Checked-in traffic fixtures must be consumed by an automated application test; keep generated recordings and replay results ignored.

Internal demo orchestration, customer rehearsals, cloud-account-specific runners, standalone traffic-analysis tools, and demo-only agent profiles belong in a separate project or private repository. Do not add planted application defects or alternate response contracts for those demonstrations.

## Development Workflow

Delivery milestones live in `plan.md`. Phases **1–9 are delivered**, except that the Phase 4 coverage item (>80% across all services) is still open. Remaining open work is **Phase 10** (production K8s / security hardening), **Phase 11** (advanced features) and **Phase 12** (platform depth: ledger, limits and FX, ISO 20022, security defaults, audit, resilience testing, GitOps and analytics). The live service inventory is in `README.md` and `architecture.md` — do not treat the historical phase checklists as the feature list.

Current application backends: `api-gateway`, `user-service`, `accounts-service`, `transactions-service`, `fraud-service`, `kyc-service`, `cards-service`, `disputes-service`, `notification-service`, `openbanking-service`, `ai-service` (+ workers), `knowledge-service` (document vault + RAG/MCP), and optional `payments-service` on overlays. Each service directory has a `CLAUDE.md` with its local commands, test env vars and invariants (plain Markdown, useful to any agent).

## Key Commands Reference

**Start development environment**: `docker compose up -d`  
**Build a Java service**: `./gradlew :<service>:bootJar` (from repository root)  
**Run tests** for the service you changed: `./gradlew :<service>:test` (Java), `go test ./...` (Go), `uv run pytest` (Python), `npm test` (frontend). The whole-monorepo suite is slow and rarely needed; the `verify-change` skill works out what a diff needs.  
**Database migrations**: `./gradlew :accounts-service:flywayMigrate`

## Implementation Guidelines

- A change ships with tests for the behaviour it adds or fixes. For open `plan.md` items, its testing criteria say what "done" means.
- Every backend except user-service (which issues tokens) validates JWTs itself. The gateway is not the only way in: the frontend calls KYC and cards over gRPC directly, and services call each other.
- Java services keep OpenTelemetry instrumentation, because the Jaeger traces and the SLO dashboards depend on it.
- Coverage gates differ by service (disputes-service >80% in CI, frontend 30% global). The >80%-everywhere goal from Phase 4 is still open. Don't lower an existing gate.
- Money movement writes the ledger row and its outbox event in one DB transaction (`docs/money-movement-recovery.md`), so a crash can neither lose nor invent an event.
- The frontend keeps JWTs in HttpOnly cookies so page scripts can't read them.

## Pull Requests and Merging

A pull request only merges into its own base branch. GitHub still shows a PR merged into a feature branch as "Merged", even though nothing reached `main` (#60–#62 were lost this way).

- Base every PR on `main`. Rebase on `main` to pick up another PR's changes; don't stack by default.
- If stacking is unavoidable, add the `stacked` label and say so in the PR body. Retarget each child to `main` (`gh pr edit <n> --base main`) after its parent merges and before merging the child.
- A change is done only when it is on `main`. After a merge, check `git merge-base --is-ancestor <merge-sha> origin/main` and that the `main` CI run is green.
- Guardrails:
  - `.github/workflows/pr-base-guard.yml` fails PRs whose base isn't `main` unless they have the `stacked` label, and comments on any PR merged elsewhere.
  - `.claude/hooks/check-pr-base.sh` blocks Claude Code from creating PRs on other bases (unless the body says `STACKED-OK`) and from merging them.
  - The repository deletes merged branches, so GitHub retargets stacked PRs to `main`.
  - A ruleset on `main` requires `ci-gate`.

## Version Bump Policy

The project uses a two-tier versioning model:

**Global version** — stored in the root `VERSION` file (e.g. `1.4.1`). This is the canonical source of truth for Docker image tags and all non-Java package versions.

**Per-service version** — each Java backend service tracks its own `serviceVersion` in `backend/<service>/gradle.properties`.

### Rules for agents and developers

| File | Who bumps it? | When? |
|------|--------------|-------|
| `backend/<service>/gradle.properties` | Agent / developer | Required in any PR that modifies code under `backend/<service>/` |
| `VERSION` | Agent / developer | When a global release version change is needed (e.g. a minor or major bump) |
| `frontend/package.json` | **CI only — do not touch** | Auto-synced from `VERSION` by the release job on push to `master` |
| `simulation-client/package.json` | **CI only — do not touch** | Auto-synced from `VERSION` by the release job on push to `master` |
| `kubernetes/base/deployments/*.yaml` | **CI only — do not touch** | Auto-updated from `VERSION` by the release job on push to `master` |

### How CI handles versioning (on push to `master`)

The default branch is `main`. Pushes to `main` build and validate images but do not publish them or sync versions. The release job below runs only on pushes to `master`.

The `update-k8s-manifests` CI job runs `make update-frontend-version` followed by `make update-k8s-version` and commits any resulting changes back to the branch. This is implemented via:

- `scripts/version.sh update-frontend` — syncs `frontend/package.json` and `simulation-client/package.json` to `VERSION`
- `scripts/version.sh update-k8s` — updates image tags in `kubernetes/base/deployments/`

The CI-only files in the table stay untouched because concurrent branches would all bump them from the same base version and conflict.

Docs-only or infra-only changes can skip a `gradle.properties` version bump. CI is the final enforcement gate.

## Current Status

Phases 1–9 are delivered apart from the open Phase 4 coverage item. Use `plan.md` for remaining Phase 10–12 work and the “Shipped since Phase 9” inventory. Use `README.md` / `architecture.md` / `docs/architecture/` for the current runtime topology.

## Agent Configuration

The Claude Code harness lives in `CLAUDE.md` files (root plus one per service or area), `.claude/settings.json` (permission denies, hooks, code-intelligence plugins), `.claude/hooks/`, `.claude/skills/` and `.claude/agents/`. The repository maintainer owns it, and `.github/CODEOWNERS` lists it with the other files that decide what passes. When a fact in a service `CLAUDE.md` changes (a command, env var, port or invariant), update it in the same PR. Review the whole configuration every 3–6 months, or after a model change, with the `claude-config-review` skill.

How a change is checked without someone watching each step:

- `scripts/check.sh` runs the policy checks and the unit tests for whatever the diff against `main` touches, and exits non-zero on any failure or missing toolchain. In cloud sessions (`CLAUDE_CODE_REMOTE=true`) the Stop hook `.claude/hooks/on-stop.sh` runs it and sends Claude back with the failure, up to three times.
- The `verify` skill starts the stack and drives the real user flows; `verify-change` covers the slower checks CI runs.
- `REVIEW.md` tells the PR reviewer what failure means here.
- Settings deny reading `.env` files, commands that can't be undone (discarding uncommitted work, force pushes, merging PRs, deleting Docker volumes, publishing) and edits to the hooks, the settings files and `scripts/check.sh`, so an agent can't loosen its own checks. To change those files, edit them yourself or override in your own `.claude/settings.local.json`.
- Cloud threads in Claude Projects don't load this repo's deny rules or hooks, so the project instructions repeat what done means and what's off limits, and CI catches the rest.

Code intelligence (LSP) is enabled for Go, TypeScript, Java and Python. Each developer installs it once per clone. Install the plugins with `claude plugin install <name>@claude-plugins-official --scope project` for `gopls-lsp`, `typescript-lsp`, `jdtls-lsp` and `pyright-lsp`. Put the language servers on `PATH`: `go install golang.org/x/tools/gopls@latest`, `npm i -g typescript-language-server typescript pyright`, and Eclipse `jdtls`. To read generated or build output that settings deny (for example while working on a code generator), override it in your own `.claude/settings.local.json`. The `reflect-on-claude-md.sh` Stop hook asks once per editing session whether a CLAUDE.md fact should change. Set `CLAUDE_SKIP_REFLECT=1` to turn it off.
