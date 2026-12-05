#!/usr/bin/env bash
# PostToolUse hook for Edit|Write: format the file Claude just changed, so
# formatting is enforced deterministically instead of by instruction.
#
# - *.go           -> gofmt -w (skips gen/ and internal/generated/)
# - frontend/**    -> prettier --write, using frontend/.prettierrc and
#                     .prettierignore (src/gen is ignored there), only when
#                     frontend/node_modules exists
#
# Never blocks: a missing formatter or a formatter error is ignored, and CI
# (format:check, gofmt in lint) stays the gate.
set -uo pipefail

file="$(jq -r '.tool_input.file_path // empty' 2>/dev/null)"
[[ -n "$file" && -f "$file" ]] || exit 0

root="${CLAUDE_PROJECT_DIR:-$(git rev-parse --show-toplevel 2>/dev/null)}"
[[ -n "$root" ]] || exit 0

case "$file" in
  */gen/*|*/generated/*|*/Generated/*) exit 0 ;;
esac

case "$file" in
  *.go)
    command -v gofmt >/dev/null 2>&1 && gofmt -w "$file" >/dev/null 2>&1
    ;;
  "$root"/frontend/*)
    case "$file" in
      *.ts|*.tsx|*.js|*.jsx|*.mjs|*.cjs|*.json|*.css|*.md)
        if [[ -x "$root/frontend/node_modules/.bin/prettier" ]]; then
          (cd "$root/frontend" && ./node_modules/.bin/prettier --write --ignore-unknown --log-level silent "$file") >/dev/null 2>&1
        fi
        ;;
    esac
    ;;
esac
exit 0
