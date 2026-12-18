---
name: claude-config-review
description: Audit this repo's Claude Code configuration (all CLAUDE.md files, .claude/settings.json, hooks, skills, agents) for stale facts and rules that no longer earn their place. Run every 3-6 months, after a major model release, or when Claude keeps making the same mistake.
disable-model-invocation: true
---

# Claude config review

The goal is a lean, current harness. Structure that helped an earlier model can hold back a newer one, so remove or fix lines; don't only add them. Background: https://claude.dev/blog/unhobbling-agent-harnesses/ and https://claude.dev/blog/rethinking-claude-code-best-practices/

## Where things belong
- Root `CLAUDE.md`: pointers and cross-cutting gotchas only. Service-specific facts go in that service's `CLAUDE.md`.
- A procedure longer than a few lines becomes a skill in `.claude/skills/`.
- A rule that must hold every time and can be checked by a script becomes a hook or a CI check, not an instruction.

## Steps
1. **Inventory:** `git ls-files '*CLAUDE.md' AGENTS.md .claude/`, with `git log -1 --format=%cs -- <file>` for when each last changed. Run `/doctor prompt-audit` (after `claude update`) for a first pass over the `CLAUDE.md` files and skills.
2. **Verify facts:** check every command, path, port, env var and script named in each `CLAUDE.md` against the code, and flag anything that no longer exists (e.g. `grep -rn '<name>'` finds nothing). For areas with many facts, `codebase-mapper` agents running in parallel keep the file reads out of your context. Also check that:
   - every `backend/*` service has a `CLAUDE.md`, and the root `CLAUDE.md` has no folder tour (only what the tree doesn't show);
   - the `permissions.deny` globs in `.claude/settings.json` still match the real generated and build dirs, every ignored file that can hold a secret (`git ls-files --others --ignored --exclude-standard --directory`), and every command here that can't be undone (discards work, merges, publishes, deploys, deletes data);
   - `scripts/check.sh` still covers every service, and `.github/CODEOWNERS` lists every file that decides what passes;
   - the contract → script table in `contracts/CLAUDE.md` matches `scripts/` and `.github/workflows/workflow-proto.yml`.
3. **Prune** what over-constrains the current model:
   - verification rituals ("double-check", "re-read before finishing") and review steps in the middle of a task. Keep checks of finished work against clear criteria (`verify-change`);
   - fixed step orders, unless the order or the completeness matters;
   - emphasis words (IMPORTANT, MUST, CRITICAL, ALWAYS/NEVER in capitals) used to buy effort. Effort is a setting, not a tone;
   - required delegation and fixed sub-agent roles. Say when delegating is worth it instead;
   - rules with no stated reason. Add when they apply and why, or delete them;
   - workarounds for old model or tool limits, such as overly narrow edit rules.
   Keep structure that enforces a boundary: permission denies, the PR-base hook, the generated-code rules, and the security and money-movement invariants.
4. **Hooks:** run each script in `.claude/hooks/` with a sample payload and confirm it still behaves (exit 0, expected JSON). For `on-stop.sh`, run it in a fresh clone with `CLAUDE_CODE_REMOTE=true CLAUDE_PROJECT_DIR=<clone>`, once as is (exit 0) and once with a test broken on purpose (exit 2), then `rm -f /tmp/check.tries`. For a hook that only prompts Claude (`reflect-on-claude-md.sh`), check whether it has produced useful changes since the last review, and remove it if not.
5. **Report:** list the changes made, the facts you couldn't verify, and suggested follow-ups for the owners. Commit the changes on a branch and open a PR to `main`.
