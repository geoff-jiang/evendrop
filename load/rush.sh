#!/usr/bin/env bash
# Runs the rush RUNS times and checks the database after each one.
set -euo pipefail
cd "$(dirname "$0")/.."
runs=${1:-20}
docker compose up -d --wait app-1 app-2
for i in $(seq "$runs"); do
  docker compose run --rm -T k6 run --quiet /load/rush.js > /tmp/evendrop-rush.log 2>&1 || {
    cat /tmp/evendrop-rush.log; echo "run $i: FAILED"; exit 1; }
  problems=$(docker compose exec -T postgres psql -U evendrop -At -f /checks/invariants.sql)
  [ -z "$problems" ] || { echo "run $i: $problems"; exit 1; }
  echo "run $i: $(sed -nE 's/^ *(claims_held|claims_refused|http_req_duration)\.*: +(.*)/\1 \2;/p' /tmp/evendrop-rush.log | tr -s ' ' | paste -sd' ' -)"
done
echo "All $runs runs passed."
