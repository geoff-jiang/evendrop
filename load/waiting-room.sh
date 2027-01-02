#!/usr/bin/env bash
# Sends 10,000 buyers through the waiting room, then checks the database.
# Turns and holds last 10 seconds, so that missed ones move on quickly.
# With WIPE_REDIS=1, everything in Redis is deleted while the queue is moving.
set -euo pipefail
cd "$(dirname "$0")/.."
export TURN_DURATION=10s HOLD_DURATION=10s BUYERS=${BUYERS:-10000}
log=/tmp/evendrop-waiting-room.log
. load/prepare.sh
docker compose run --rm -T k6 run --quiet /load/waiting-room.js > "$log" 2>&1 &
load=$!
until grep -q "drop [0-9a-f]" "$log"; do kill -0 "$load" && sleep 1; done
echo "Watch it: http://localhost:8080/board.html?drop=$(grep -oE 'drop [0-9a-f-]{36}' "$log" | cut -c6-)"
if [ -n "${WIPE_REDIS:-}" ]; then
  until docker compose exec -T postgres psql -U evendrop -Atc "select count(*) from entries e
      join drops d on d.id = e.drop_id where e.status = 'claimed' and d.sold_out_at is null" | grep -qE '[1-9]'; do
    kill -0 "$load" 2>/dev/null || break
    sleep 0.5
  done
  docker compose exec -T redis redis-cli flushall > /dev/null
  echo "Redis wiped"
fi
wait "$load" || { tail -60 "$log"; echo "FAILED"; exit 1; }
problems=$(docker compose exec -T postgres psql -U evendrop -At -f /checks/invariants.sql)
[ -z "$problems" ] || { echo "$problems"; exit 1; }
grep -E '✓|(claim_time|position_time|turns_missed|holds_left_unpaid|http_reqs|unexpected_answers)\.' "$log"
echo "Passed."
