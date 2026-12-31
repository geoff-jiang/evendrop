#!/usr/bin/env bash
# Compares two ways to search for a free ticket: 40 connections, 200 tickets, alternating runs.
set -euo pipefail
cd "$(dirname "$0")/.."
pg() { docker compose exec -T postgres "$@"; }
docker compose up -d --wait postgres
pg dropdb -U evendrop --if-exists evendrop_bench
pg createdb -U evendrop evendrop_bench
trap 'pg dropdb -U evendrop --if-exists evendrop_bench' EXIT
pg psql -q -U evendrop evendrop_bench < server/src/main/resources/db/migration/V1__tickets_and_holds.sql
pg psql -q -U evendrop evendrop_bench <<'SQL'
insert into drops (id, name, ticket_count) values ('00000000-0000-0000-0000-000000000001', 'bench', 200);
insert into holds (id, drop_id, account_id, quantity, status, expires_at)
values ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', gen_random_uuid(), 1, 'active', now());
insert into tickets (drop_id, number) select '00000000-0000-0000-0000-000000000001', n from generate_series(1, 200) n;
SQL
for round in 1 2 3; do
  for search in first random; do
    pg pgbench -n -U evendrop -c 40 -j 4 -T "${SECONDS_EACH:-6}" -f "/bench/claim-$search.sql" evendrop_bench \
      | awk -v s="$search" '/latency average/ {l=$4} /failed/ {f=$5} /^tps/ {printf "%-7s %6.0f claims/s  %5.2f ms average  %s failed\n", s, $3, l, f}'
  done
done
