#!/bin/sh
# Create (or top up) the local development CA and per-service leaf certificates
# used for service-to-service mTLS. DEV ONLY: the CA key lives next to the leaves.
#
# Idempotent: an existing CA is reused, and a leaf is only (re)issued when its
# certificate or key is missing, no longer verifies against the CA, or expires
# within 30 days, so running it on every `docker compose up` (the `certs-init`
# service) is safe and cheap.
#
# Usage: dev-ca.sh [output-dir]           (default: certs/dev)
#        DEV_CA_SERVICES="a b c" dev-ca.sh   override the list of leaf identities
#
# Each leaf has CN = SAN DNS name = the service name, which is also what the Go
# servers match against MTLS_ALLOWED_CLIENTS.
set -eu
out="${1:-certs/dev}"
services="${DEV_CA_SERVICES:-fraud-service kyc-service cards-service frontend transactions-service payments-worker}"
renew_before=$((30 * 24 * 3600))

mkdir -p "$out"
umask 077

if [ ! -f "$out/ca.crt" ] || [ ! -f "$out/ca.key" ]; then
  openssl req -x509 -newkey rsa:2048 -nodes -keyout "$out/ca.key" -out "$out/ca.crt" \
    -days 365 -subj "/CN=banking-dev-ca" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
  echo "created CA in $out"
fi

for name in $services; do
  if [ -f "$out/$name.crt" ] && [ -f "$out/$name.key" ] \
     && openssl x509 -checkend "$renew_before" -noout -in "$out/$name.crt" >/dev/null 2>&1 \
     && openssl verify -CAfile "$out/ca.crt" "$out/$name.crt" >/dev/null 2>&1; then
    continue
  fi
  openssl req -newkey rsa:2048 -nodes -keyout "$out/$name.key" -out "$out/$name.csr" -subj "/CN=$name"
  cat > "$out/$name.ext" <<EXT
subjectAltName=DNS:$name,DNS:localhost,IP:127.0.0.1
extendedKeyUsage=serverAuth,clientAuth
keyUsage=critical,digitalSignature,keyEncipherment
EXT
  openssl x509 -req -in "$out/$name.csr" -CA "$out/ca.crt" -CAkey "$out/ca.key" -CAcreateserial \
    -out "$out/$name.crt" -days 90 -extfile "$out/$name.ext"
  rm -f "$out/$name.csr" "$out/$name.ext"
  echo "issued $name"
done

# Service containers run as different non-root users and mount this directory
# read-only, so the public material and the leaf keys are world-readable. The CA
# key stays root-only (umask 077 above). Dev only: production uses the mesh or a
# real PKI (see docs/security-architecture.md).
chmod 755 "$out"
chmod 644 "$out/ca.crt" "$out"/*.crt
for name in $services; do chmod 644 "$out/$name.key"; done
chmod 600 "$out/ca.key"
echo "certificates ready in $out"
