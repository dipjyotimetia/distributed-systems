# AGENTS.md

This file is the **single** place for AI coding assistants and other automated agents working in this repository. It is intentionally tool-agnostic (no vendor-specific duplicate instruction files).

## Essential Reading

Before working on this codebase, read:

- `README.md` — Project overview, architecture, and development commands
- `plan.md` — Implementation plan with phases and testing criteria for each sub-phase
- `architecture.md` — System architecture and design decisions

## Repository Scope

Keep application services, deployment assets, and automated application tests in this repository. Checked-in traffic fixtures must be consumed by an automated application test; keep generated recordings and replay results ignored.

Internal demo orchestration, customer rehearsals, cloud-account-specific runners, standalone traffic-analysis tools, and demo-only agent profiles belong in a separate project or private repository. Do not add planted application defects or alternate response contracts for those demonstrations.

## Development Workflow

Delivery milestones live in `plan.md`. Phases **1–9 are delivered**, except that the Phase 4 coverage item (>80% across all services) is still open. Remaining open work is **Phase 10** (production K8s / security hardening), **Phase 11** (advanced features) and **Phase 12** (platform depth: ledger, limits and FX, ISO 20022, security defaults, audit, resilience testing, GitOps and analytics). The live service inventory is in `README.md` and `architecture.md` — do not treat the historical phase checklists as the feature list.

Current application backends: `api-gateway`, `user-service`, `accounts-service`, `transactions-service`, `fraud-service`, `kyc-service`, `cards-service`, `disputes-service`, `notification-service`, `openbanking-service`, `ai-service` (+ workers), `knowledge-service` (document vault + RAG/MCP), and optional `payments-service` on overlays. Each service directory has a `CLAUDE.md` with its local commands, test env vars and invariants (plain Markdown, useful to any agent).

## Key Commands Reference

**Start development environment**: `docker compose up -d`  
**Build service**: `./gradlew :accounts-service:bootJar` (from repository root)
**Run tests**: `./gradlew test` (backend), `uv sync && uv run pytest` (Python services), or `npm test` (frontend)
**Database migrations**: `./gradlew :accounts-service:flywayMigrate`

## Implementation Guidelines

- Always implement testing criteria for each sub-phase before proceeding
- All services except user-service must implement JWT validation middleware
- Use OpenTelemetry instrumentation in all Java services
- Maintain >80% test coverage for all services
- Follow atomic transaction patterns in transactions-service
- Store JWT tokens in HttpOnly cookies on frontend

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

**Do NOT manually bump `frontend/package.json` or `simulation-client/package.json`.** Doing so creates merge conflicts across concurrent branches because multiple agents will all bump from the same base version independently. Let CI handle it.

Docs-only or infra-only changes can skip a `gradle.properties` version bump. CI is the final enforcement gate.

## Current Status

Phases 1–9 are delivered apart from the open Phase 4 coverage item. Use `plan.md` for remaining Phase 10–12 work and the “Shipped since Phase 9” inventory. Use `README.md` / `architecture.md` / `docs/architecture/` for the current runtime topology.

## Agent Configuration

The Claude Code harness lives in `CLAUDE.md` files (root plus one per service or area), `.claude/settings.json` (permission denies for generated and build output, hooks, code-intelligence plugins), `.claude/hooks/`, `.claude/skills/` and `.claude/agents/`. The repository maintainer owns it. When a fact in a service `CLAUDE.md` changes (a command, env var, port or invariant), update it in the same PR. Review the whole configuration every 3–6 months, or after a major model release, with the `claude-config-review` skill.

Code intelligence (LSP) is enabled for Go, TypeScript, Java and Python. Each developer installs it once per clone. Install the plugins with `claude plugin install <name>@claude-plugins-official --scope project` for `gopls-lsp`, `typescript-lsp`, `jdtls-lsp` and `pyright-lsp`. Put the language servers on `PATH`: `go install golang.org/x/tools/gopls@latest`, `npm i -g typescript-language-server typescript pyright`, and Eclipse `jdtls`. To read generated or build output that settings deny (for example while working on a code generator), override it in your own `.claude/settings.local.json`. The Stop hook asks once per editing session whether a CLAUDE.md fact should change. Set `CLAUDE_SKIP_REFLECT=1` to turn it off.
