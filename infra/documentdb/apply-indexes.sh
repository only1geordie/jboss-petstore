#!/usr/bin/env bash
#
# apply-indexes.sh — applies infra/documentdb/mongo-indexes.json to the
# DocumentDB cluster identified by the docdb/order-service/{env} secret.
#
# Phase 0 step 1 of the Mongo → DocumentDB Migration Guide. Idempotent:
# createIndex() is a no-op when the index already exists with matching
# definition.
#
# Usage:
#   APP_ENV=staging ./apply-indexes.sh
#   APP_ENV=prod    ./apply-indexes.sh --merge s3://acme-migration-artifacts-eu-west-1/order-service/profiler-indexes-snapshot.json

set -euo pipefail

: "${APP_ENV:?APP_ENV must be set (dev|staging|prod)}"

MANIFEST="$(dirname "$0")/mongo-indexes.json"
MERGE_S3=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --merge) MERGE_S3="$2"; shift 2 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

URI="$(aws secretsmanager get-secret-value \
        --secret-id "docdb/order-service/${APP_ENV}" \
        --query SecretString --output text \
      | jq -r '.uri')"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cp "$MANIFEST" "$WORK/manifest.json"

if [[ -n "$MERGE_S3" ]]; then
  aws s3 cp "$MERGE_S3" "$WORK/profiler.json"
  jq -s '.[0].indexes + .[1].indexes | {indexes: .}' \
     "$WORK/manifest.json" "$WORK/profiler.json" > "$WORK/merged.json"
  MANIFEST_TO_APPLY="$WORK/merged.json"
else
  MANIFEST_TO_APPLY="$WORK/manifest.json"
fi

# Render mongosh script that issues one createIndex() per entry.
jq -r '.indexes[]
       | "db.getSiblingDB(\"audit\").getCollection(\""
         + (.collection | split(".")[-1])
         + "\").createIndex("
         + (.keys|tostring)
         + ", "
         + (.options|tostring)
         + ");"' \
   "$MANIFEST_TO_APPLY" > "$WORK/apply.js"

mongosh "$URI" --tlsAllowInvalidHostnames --quiet "$WORK/apply.js"
echo "{\"event\":\"docdb_indexes_applied\",\"env\":\"${APP_ENV}\",\"manifest\":\"${MANIFEST_TO_APPLY}\"}"
