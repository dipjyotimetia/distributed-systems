#!/bin/sh
# Adds three sample customers with six months of history to the local Compose stack.
# Run it once, after every service is up. See database/seeds/sample-customers.sql.
set -eu

cd "$(dirname "$0")/../.."
docker compose exec -T postgres psql -U postgres -d banking_app -v bsb="${BANK_BSB:-}" \
  < database/seeds/sample-customers.sql
echo "Sign in as mia.nguyen, priya.sharma or jack.oconnor with the password Kookaburra7."
