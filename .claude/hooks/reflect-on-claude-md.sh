#!/usr/bin/env bash
# Stop hook: once per session, after a session that edited files, ask Claude to
# consider whether it learned a durable, non-obvious fact that belongs in a
# CLAUDE.md, while the context is still fresh. Claude proposes the change in
# its final message; it does not edit CLAUDE.md unless the user asked.
#
# Opt out with CLAUDE_SKIP_REFLECT=1.
set -uo pipefail

[[ "${CLAUDE_SKIP_REFLECT:-}" == "1" ]] && exit 0

payload="$(cat)"
[[ "$(jq -r '.stop_hook_active // false' <<<"$payload")" == "true" ]] && exit 0

session="$(jq -r '.session_id // empty' <<<"$payload")"
transcript="$(jq -r '.transcript_path // empty' <<<"$payload")"
[[ -n "$session" && -f "$transcript" ]] || exit 0

marker="${TMPDIR:-/tmp}/claude-reflect-${session//[^A-Za-z0-9_-]/}"
[[ -e "$marker" ]] && exit 0

# Only after sessions that changed files.
grep -qE '"name":"(Edit|Write|MultiEdit|NotebookEdit)"' "$transcript" || exit 0
touch "$marker"

jq -n '{decision: "block", reason: "Before finishing: did this session uncover a durable, non-obvious fact about this repo (a gotcha, a required env var, a command that differs from what CLAUDE.md says, or a stale CLAUDE.md line)? If yes, add one short line at the end of your final message proposing the exact CLAUDE.md change and which file (the nearest service CLAUDE.md, or root only if it is repo-wide). Do not edit CLAUDE.md unless the user asked. If nothing qualifies, finish without mentioning this."}'
