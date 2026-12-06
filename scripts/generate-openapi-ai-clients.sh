#!/usr/bin/env bash
# Regenerate ai-service's OpenAPI code from contracts/openapi:
#   backend/ai-service/{transactions,accounts,disputes}_client  (openapi-generator `python` client)
#   backend/ai-service/ai_contract                               (openapi-generator `python-fastapi` server)
# Usage: scripts/generate-openapi-ai-clients.sh [output-root]   (default: backend/ai-service)
# scripts/check-contract-drift.sh runs this into a temp dir and diffs.
set -euo pipefail
cd "$(dirname "$0")/.."
output="${1:-backend/ai-service}"
generated="$(mktemp -d)"
trap 'rm -rf "$generated"' EXIT
# Same pinned CLI as scripts/generate-openapi-financial-clients.sh.
version=7.14.0
artifact="openapi-generator-cli-$version.jar"
cache_dir="${OPENAPI_GENERATOR_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/openapi-generator}"
mkdir -p "$cache_dir"
jar="$cache_dir/$artifact"
if [[ ! -f "$jar" ]]; then
  curl -fsS --retry 3 "https://repo.maven.apache.org/maven2/org/openapitools/openapi-generator-cli/$version/$artifact" \
    -o "$jar.partial"
  mv "$jar.partial" "$jar"
fi
skip=apiDocs=false,modelDocs=false,apiTests=false,modelTests=false

for spec in transactions accounts disputes; do
  package="${spec}_client"
  java -jar "$jar" generate -i "contracts/openapi/$spec.yaml" -g python -o "$generated/$package" \
    --additional-properties="packageName=$package,projectName=$package" --global-property="$skip" >/dev/null
  rm -rf "${output:?}/$package"
  mkdir -p "$output"
  cp -R "$generated/$package/$package" "$output/$package"
done

java -jar "$jar" generate -i contracts/openapi/ai.yaml -g python-fastapi -o "$generated/ai_contract" \
  --additional-properties=packageName=ai_contract --global-property="$skip" >/dev/null
rm -rf "${output:?}/ai_contract"
cp -R "$generated/ai_contract/src/ai_contract" "$output/ai_contract"
