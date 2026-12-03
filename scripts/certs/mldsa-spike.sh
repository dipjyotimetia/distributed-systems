#!/bin/sh
# ML-DSA-65 mTLS spike. MANUAL EXPERIMENT, not wired into Compose or CI.
#
# Issues an ML-DSA-65 CA plus a server and a client leaf, then runs `openssl s_server` and
# `openssl s_client` locally to show whether OpenSSL itself completes a mutually
# authenticated TLS 1.3 handshake with ML-DSA certificates and the X25519MLKEM768 hybrid
# key exchange. It says nothing about Go, the JVM or Node, which have no ML-DSA TLS
# signature schemes yet; it only answers "is the certificate side viable at all".
#
# Usage: mldsa-spike.sh [work-dir]   (default: a fresh mktemp -d, removed on success)
#
# Needs OpenSSL >= 3.5 (ML-DSA and ML-KEM are built in). With an older OpenSSL it prints a
# message and exits 0. The certs-init image (alpine) ships a new enough OpenSSL, so e.g.
#   docker run --rm -v "$PWD/scripts/certs:/s" alpine:3.24.4 sh -c 'apk add -q openssl && sh /s/mldsa-spike.sh /tmp/spike'
set -eu

ver=$(openssl version | awk '{print $2}')
major=${ver%%.*}
rest=${ver#*.}
minor=${rest%%.*}
if [ "$major" -lt 3 ] || { [ "$major" -eq 3 ] && [ "$minor" -lt 5 ]; }; then
  echo "mldsa-spike: OpenSSL $ver found, need >= 3.5 for ML-DSA; skipping (nothing verified)."
  exit 0
fi

cleanup=0
if [ $# -ge 1 ]; then
  dir="$1"
  mkdir -p "$dir"
else
  dir=$(mktemp -d)
  cleanup=1
fi
cd "$dir"
port="${MLDSA_SPIKE_PORT:-14443}"
group="X25519MLKEM768"

echo "== OpenSSL $ver, ML-DSA-65, group $group, workdir $dir"

openssl genpkey -algorithm ML-DSA-65 -out ca.key
openssl req -x509 -new -key ca.key -out ca.crt -days 7 -subj "/CN=mldsa-spike-ca" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"

issue() { # name, extendedKeyUsage
  openssl genpkey -algorithm ML-DSA-65 -out "$1.key"
  openssl req -new -key "$1.key" -out "$1.csr" -subj "/CN=$1"
  printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=%s\nkeyUsage=critical,digitalSignature\n' "$2" > "$1.ext"
  openssl x509 -req -in "$1.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -out "$1.crt" -days 7 -extfile "$1.ext"
}
issue server serverAuth
issue client clientAuth

openssl verify -CAfile ca.crt server.crt client.crt
openssl x509 -noout -text -in server.crt | grep -E 'Signature Algorithm|Public Key Algorithm' | sort -u

openssl s_server -accept "$port" -cert server.crt -key server.key -CAfile ca.crt -Verify 1 \
  -tls1_3 -groups "$group" -naccept 1 -www >server.log 2>&1 &
srv=$!
trap 'kill $srv 2>/dev/null || true' EXIT
sleep 1

if echo | openssl s_client -connect "127.0.0.1:$port" -CAfile ca.crt -cert client.crt -key client.key \
     -tls1_3 -groups "$group" -verify_return_error -brief >client.log 2>&1; then
  echo "== handshake OK"
else
  echo "== handshake FAILED"
fi
cat client.log
# Expected on success: Protocol TLSv1.3, Peer signature type mldsa65, Negotiated TLS1.3 group X25519MLKEM768.

if [ "$cleanup" = 1 ]; then rm -rf "$dir"; fi
