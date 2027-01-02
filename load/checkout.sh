#!/usr/bin/env bash
# Sells 200 tickets while the payment worker is killed and restarted, then checks the database.
# Every payment event is delivered three times.
set -euo pipefail
cd "$(dirname "$0")/.."
log=/tmp/evendrop-checkout.log
docker compose up -d --wait app-1 app-2 worker
docker compose run --rm -T k6 run --quiet /load/checkout.js > "$log" 2>&1 &
load=$!
sold() {
  docker compose exec -T postgres psql -U evendrop -Atc "select count(*) from holds
    where status = 'paid' and drop_id = (select id from drops order by created_at desc limit 1)"
}
for _ in $(seq 100); do
  count=$(sold)
  if [ "$count" -ge 20 ] && [ "$count" -lt 200 ]; then break; fi
  sleep 0.1
done
docker compose kill worker
echo "worker killed after $(sold) of 200 sales"
sleep 3
docker compose up -d worker
echo "worker restarted"
wait "$load" || { cat "$log"; echo "FAILED"; exit 1; }
problems=$(docker compose exec -T postgres psql -U evendrop -At -f /checks/invariants.sql)
[ -z "$problems" ] || { echo "$problems"; exit 1; }
grep -E '✓|sales|payment_to_sale' "$log"
echo "Passed."
