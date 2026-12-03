#!/bin/sh
# Create (or top up) the local development CA and per-service leaf certificates
# used for service-to-service mTLS. DEV ONLY.
#
# Usage: dev-ca.sh [public-dir [private-dir]]
#   public-dir   default certs/dev. Receives one sub-directory per service holding only what
#                that service needs: ca.crt, tls.crt, tls.key. Compose mounts a single
#                sub-directory into each container (volume `subpath`), so a service never sees
#                another service's key.
#   private-dir  default <public-dir>/ca-private. Holds the CA key and serial file. In Compose
#                it is a separate volume that only `certs-init` mounts.
#
# Environment:
#   DEV_CA_SERVICES  space separated `name[:uid]` entries (default below). The leaf CN and
#                    SAN DNS name equal `name`, which is what MTLS_ALLOWED_CLIENTS matches.
#                    With a uid, and when run as root, the service directory and key are
#                    chown'ed to that uid and the key is 0600; otherwise the key is 0644 so
#                    host use by any user keeps working.
#
# The SAN also lists the Kubernetes Service name (banking-<name without -service>), which
# JVM clients verify against the target host.
#
# Idempotent: the CA is reused until it expires within 30 days, then the CA and every leaf are
# replaced. A leaf is (re)issued when missing, no longer verifying against the CA, or expiring
# within 30 days. Running it on every `docker compose up` (the `certs-init` service) is cheap.
set -eu
out="${1:-certs/dev}"
priv="${2:-$out/ca-private}"
# Container runtime uids: fraud 10001 (Dockerfile), kyc/cards/payments 65532, frontend and
# transactions and accounts 1001.
services="${DEV_CA_SERVICES:-fraud-service:10001 kyc-service:65532 cards-service:65532 frontend:1001 transactions-service:1001 payments-worker:65532 accounts-service:1001}"
renew_before=$((30 * 24 * 3600))

umask 077
mkdir -p "$out" "$priv"
chmod 755 "$out"
chmod 700 "$priv"

if [ -f "$priv/ca.crt" ] && [ -f "$priv/ca.key" ] \
   && openssl x509 -checkend "$renew_before" -noout -in "$priv/ca.crt" >/dev/null 2>&1; then
  :
else
  if [ -f "$priv/ca.crt" ]; then echo "CA missing a key or expiring within 30 days: rotating CA and all leaves"; fi
  rm -f "$priv/ca.crt" "$priv/ca.key" "$priv/ca.srl"
  openssl req -x509 -newkey rsa:2048 -nodes -keyout "$priv/ca.key" -out "$priv/ca.crt" \
    -days 365 -subj "/CN=banking-dev-ca" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
  echo "created CA"
fi

for entry in $services; do
  name="${entry%%:*}"
  uid=""
  case "$entry" in *:*) uid="${entry#*:}" ;; esac
  dir="$out/$name"
  mkdir -p "$dir"
  if [ ! -f "$dir/tls.crt" ] || [ ! -f "$dir/tls.key" ] \
     || ! openssl x509 -checkend "$renew_before" -noout -in "$dir/tls.crt" >/dev/null 2>&1 \
     || ! openssl verify -CAfile "$priv/ca.crt" "$dir/tls.crt" >/dev/null 2>&1; then
    openssl req -newkey rsa:2048 -nodes -keyout "$dir/tls.key" -out "$dir/tls.csr" -subj "/CN=$name"
    cat > "$dir/tls.ext" <<EXT
subjectAltName=DNS:$name,DNS:banking-${name%-service},DNS:localhost,IP:127.0.0.1
extendedKeyUsage=serverAuth,clientAuth
keyUsage=critical,digitalSignature,keyEncipherment
EXT
    openssl x509 -req -in "$dir/tls.csr" -CA "$priv/ca.crt" -CAkey "$priv/ca.key" -CAcreateserial \
      -out "$dir/tls.crt" -days 90 -extfile "$dir/tls.ext"
    rm -f "$dir/tls.csr" "$dir/tls.ext"
    echo "issued $name"
  fi
  cp "$priv/ca.crt" "$dir/ca.crt"
  chmod 644 "$dir/ca.crt" "$dir/tls.crt"
  if [ -n "$uid" ] && [ "$(id -u)" = "0" ] && chown -R "$uid:$uid" "$dir" 2>/dev/null; then
    chmod 750 "$dir"
    chmod 600 "$dir/tls.key"
  else
    chmod 755 "$dir"
    chmod 644 "$dir/tls.key"
  fi
done
echo "certificates ready in $out (CA key in $priv)"
