#!/usr/bin/env bash
# PreToolUse hook for Bash: keep pull requests aimed at main.
#
# - `gh pr create` with --base/-B other than main is denied unless the command
#   contains STACKED-OK (put it in the PR body to stack on purpose).
# - `gh pr merge` is denied when the PR's base branch is not main, because a
#   merge into a feature branch never reaches main (see PRs #60-#62).
#
# Reads the hook payload on stdin; prints a deny decision as JSON, or nothing.
set -euo pipefail

payload="$(cat)"
command="$(jq -r '.tool_input.command // empty' <<<"$payload")"
[[ -z "$command" ]] && exit 0
[[ "$command" == *"gh pr create"* || "$command" == *"gh pr merge"* ]] || exit 0

deny() {
  jq -n --arg reason "$1" '{hookSpecificOutput: {hookEventName: "PreToolUse",
    permissionDecision: "deny", permissionDecisionReason: $reason}}'
  exit 0
}

# Pull the args that follow `gh pr <sub>` out with shlex so quoting is respected.
args_after() {
  python3 -c '
import shlex, sys
try:
    toks = shlex.split(sys.argv[1], posix=True)
except ValueError:
    sys.exit(0)
sub = sys.argv[2]
for i in range(len(toks) - 2):
    if toks[i:i + 3] == ["gh", "pr", sub]:
        rest = []
        for t in toks[i + 3:]:
            if t in ("&&", "||", ";", "|"):
                break
            rest.append(t)
        print("\n".join(rest))
        break
' "$command" "$1"
}

if [[ "$command" == *"gh pr create"* ]]; then
  base=""
  prev=""
  while IFS= read -r tok; do
    case "$prev" in --base|-B) base="$tok" ;; esac
    case "$tok" in --base=*) base="${tok#--base=}" ;; esac
    prev="$tok"
  done < <(args_after create)
  if [[ -n "$base" && "$base" != "main" && "$command" != *"STACKED-OK"* ]]; then
    deny "PR base is '$base', not main. A PR merged into a feature branch never reaches main. Base it on main, or put STACKED-OK in the PR body and retarget every stacked PR to main before merging."
  fi
  exit 0
fi

# gh pr merge [<number>|<url>|<branch>] [flags]
ref=""
prev=""
while IFS= read -r tok; do
  if [[ -z "$ref" && "$tok" != -* && ! "$prev" =~ ^-(-repo|R|-subject|t|-body|b|-body-file|F|-match-head-commit|-author-email|A)$ ]]; then
    ref="$tok"
  fi
  prev="$tok"
done < <(args_after merge)

if ! base="$(gh pr view ${ref:+"$ref"} --json baseRefName -q .baseRefName 2>/dev/null)"; then
  exit 0  # Cannot resolve the PR (offline, no PR); let gh report its own error.
fi
if [[ -n "$base" && "$base" != "main" ]]; then
  deny "This PR's base is '$base', not main, so merging it will not put the change on main. Retarget it first: gh pr edit ${ref:-<pr>} --base main"
fi
exit 0
