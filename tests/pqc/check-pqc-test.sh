#!/usr/bin/env bash
# Self-test for scripts/check-pqc.sh: builds fixture trees and asserts flag/accept behaviour.
set -u
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$here/../../scripts/check-pqc.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
fails=0

# expect <name> <0|1>: run the checker against $tmp/tree
expect() {
  bash "$script" "$tmp/tree" >"$tmp/out" 2>&1
  rc=$?
  if [ "$rc" -ne "$2" ]; then
    echo "FAIL: $1 (exit $rc, wanted $2)"; cat "$tmp/out"; fails=$((fails + 1))
  else
    echo "ok: $1"
  fi
}
fresh() { rm -rf "$tmp/tree"; mkdir -p "$tmp/tree/backend/svc/internal/mtls" "$tmp/tree/scripts"; }

fresh; expect "empty tree passes" 0

fresh; printf 'c := &tls.Config{MinVersion: tls.VersionTLS12}\n' >"$tmp/tree/backend/svc/internal/mtls/mtls.go"
expect "TLS 1.2 in mtls helper flagged" 1
grep -q 'mtls.go:1:' "$tmp/out" || { echo "FAIL: missing file:line message"; fails=$((fails + 1)); }

fresh; printf 'c := &tls.Config{MinVersion: tls.VersionTLS13}\n' >"$tmp/tree/backend/svc/internal/mtls/mtls.go"
expect "TLS 1.3 accepted" 0

fresh; printf 'c := &tls.Config{MinVersion: tls.VersionTLS12}\n' >"$tmp/tree/backend/svc/internal/mtls/mtls_test.go"
expect "TLS 1.2 in test file ignored" 0

fresh; printf 'c := &tls.Config{CurvePreferences: []tls.CurveID{tls.CurveP256}}\n' >"$tmp/tree/backend/svc/a.go"
expect "CurvePreferences without X25519MLKEM768 flagged" 1

fresh; printf 'c := &tls.Config{CurvePreferences: []tls.CurveID{\n  tls.X25519MLKEM768,\n  tls.X25519,\n}}\n' >"$tmp/tree/backend/svc/a.go"
expect "CurvePreferences with X25519MLKEM768 accepted" 0

fresh; printf 'c := &tls.Config{\n  CurvePreferences: curvePreferences(),\n}\n' >"$tmp/tree/backend/svc/a.go"
expect "CurvePreferences from a helper call accepted" 0

fresh; printf 'openssl req -newkey rsa:2048 -nodes\n' >"$tmp/tree/scripts/gen.sh"
expect "rsa:2048 flagged" 1

fresh; printf 'openssl req -newkey rsa:3072 -nodes\n' >"$tmp/tree/scripts/gen.sh"
expect "rsa:3072 accepted" 0

fresh; printf 'rsa:2048) k=1 ;; # pqc-allow explicit opt-in\n' >"$tmp/tree/scripts/gen.sh"
expect "pqc-allow marker accepted" 0

fresh; printf 'kpg.initialize(2048);\n' >"$tmp/tree/scripts/K.java"
expect "KeyPairGenerator 2048 flagged" 1

fresh; printf 'k, _ := rsa.GenerateKey(rand.Reader, 2048)\n' >"$tmp/tree/backend/svc/k.go"
expect "rsa.GenerateKey 2048 flagged" 1

fresh; printf 'ssh-keygen -t rsa -b 2048 -f k\n' >"$tmp/tree/scripts/s.sh"
expect "ssh-keygen rsa 2048 flagged" 1

fresh; printf 'k, _ := rsa.GenerateKey(rand.Reader, 2048)\n' >"$tmp/tree/backend/svc/k_test.go"
expect "weak RSA in test file ignored" 0

if [ "$fails" -eq 0 ]; then echo "check-pqc self-test: OK"; else echo "check-pqc self-test: $fails failure(s)"; exit 1; fi
