#!/usr/bin/env bash
# CI guard for post-quantum-crypto hygiene. Exits 1 with file:line messages on:
#   (a) Go mTLS helpers (backend/*/internal/mtls/*.go, non-test) allowing TLS < 1.3
#   (b) Go CurvePreferences (backend, non-test) that omit X25519MLKEM768
#   (c) RSA key generation below 3072 bits in non-test code and scripts
# A line containing `pqc-allow` is exempt from every rule (explicit, reviewed opt-in).
# Usage: scripts/check-pqc.sh [repo-root]   (default: the repository containing this script)
set -u
root="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
cd "$root" || exit 2
fail=0

report() { # file:line:text, message
  printf '%s: %s\n' "${1%%:*}:$(echo "$1" | cut -d: -f2)" "$2"
  fail=1
}

# Drop test files, pqc-allow lines and full-line comments from "file:line:text" input.
filter() {
  grep -vE '(_test\.go|Test\.java|Tests\.java|\.test\.[jt]sx?|\.spec\.[jt]sx?|/test_[^/]*\.py|/src/test/|/tests?/|/testdata/):' |
    grep -v 'pqc-allow' |
    grep -vE '^[^:]+:[0-9]+:[[:space:]]*(#|//|/\*|\*[[:space:]/]|\*$)'
}

# (a) minimum TLS version in the Go mTLS helpers
while IFS= read -r hit; do
  report "$hit" "mTLS helper must require TLS 1.3 (MinVersion: tls.VersionTLS13)"
done < <(grep -nHE 'tls\.Version(TLS1[012]|SSL30)\b' backend/*/internal/mtls/*.go 2>/dev/null | filter)

# (b) literal CurvePreferences lists ([]tls.CurveID{...}) must include X25519MLKEM768 (look at the next few lines too)
while IFS= read -r f; do
  while IFS= read -r ln; do
    window="$(sed -n "${ln},$((ln + 5))p" "$f")"
    case "$window" in *pqc-allow*) continue ;; esac
    case "$window" in
      *X25519MLKEM768*) ;;
      *) report "$f:$ln:" "CurvePreferences must include tls.X25519MLKEM768" ;;
    esac
  done < <(grep -nE 'CurvePreferences[^=]*[:=][[:space:]]*\[\]tls\.CurveID' "$f" | cut -d: -f1)
done < <(grep -rlE --include='*.go' 'CurvePreferences[^=]*[:=][[:space:]]*\[\]tls\.CurveID' backend 2>/dev/null |
  grep -vE '_test\.go$|/gen/|/vendor/')

# (c) weak RSA key generation
rsa_re='(-newkey[ =]+rsa:(512|1024|2048)\b|rsa:(512|1024|2048)\b|genrsa[^#]*[ ](512|1024|2048)\b|KeyPairGenerator[^;]*initialize\((512|1024|2048)\)|\.initialize\((1024|2048)\)|rsa\.GenerateKey\([^,]+,[[:space:]]*(512|1024|2048)\)|ssh-keygen[^#]*-t[ ]+rsa[^#]*-b[ ]+(1024|2048)\b|ssh-keygen[^#]*-b[ ]+(1024|2048)[^#]*-t[ ]+rsa)'
while IFS= read -r hit; do
  report "$hit" "RSA key generation below 3072 bits (use ec:P-256 / rsa:3072+, or mark pqc-allow)"
done < <(grep -rInE "$rsa_re" . \
  --exclude-dir=.git --exclude-dir=node_modules --exclude-dir=.venv --exclude-dir=build \
  --exclude-dir=.gradle --exclude-dir=vendor --exclude-dir=openwiki --exclude-dir=docs \
  --exclude-dir=gen --exclude-dir=.claude --exclude-dir=.next \
  --exclude='check-pqc.sh' --exclude='check-pqc-test.sh' --exclude='*.md' 2>/dev/null |
  sed 's#^\./##' | filter)

if [ "$fail" -ne 0 ]; then
  echo "check-pqc: FAILED" >&2
  exit 1
fi
echo "check-pqc: OK"
