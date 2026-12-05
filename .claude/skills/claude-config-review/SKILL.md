---
name: claude-config-review
description: Audit this repo's Claude Code configuration (all CLAUDE.md files, .claude/settings.json, hooks, skills, agents) for stale facts and rules that no longer earn their place. Run every 3-6 months, after a major model release, or when Claude keeps making the same mistake.
disable-model-invocation: true
---

# Claude config review

The goal is a lean, current harness. Remove or fix lines; don't only add them.

1. **Inventory:** `git ls-files '*CLAUDE.md' AGENTS.md .claude/`. For each file, note when it last changed: `git log -1 --format=%cs -- <file>`.
2. **Verify facts:** use the `codebase-mapper` agent (one per area, in parallel) to check every command, path, port, env var, and script named in each CLAUDE.md against the code. Flag anything that no longer exists, for example `grep -rn '<name>'` returns nothing. Check:
   - every `backend/*` service has a `CLAUDE.md`, and the root codebase map lists every top-level dir and service;
   - the `permissions.deny` globs in `.claude/settings.json` still match the real generated/build dirs;
   - the contract → script table in `contracts/CLAUDE.md` matches `scripts/` and `.github/workflows/workflow-proto.yml`.
3. **Prune:**
   - root `CLAUDE.md` holds only pointers and cross-cutting gotchas; move service-specific lines down;
   - a procedure longer than a few lines becomes a skill;
   - a rule that must always hold and can be checked by a script becomes a hook or CI check;
   - drop instructions that work around old model or tool limits, such as overly narrow edit rules.
4. **Hooks:** run each script in `.claude/hooks/` with a sample payload and confirm it still behaves (exit 0, expected JSON).
5. **Report:** list the changes made, the facts you couldn't verify, and the suggested owner follow-ups. Commit the changes on a branch and open a PR to `main`.
