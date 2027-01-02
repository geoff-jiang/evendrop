# Starts the servers and signs in the simulated buyers. Sourced by the other scripts.
# All of them share one address, so the limit per address has to go.
export RATE_LIMIT_ADDRESS=1000000
docker compose up -d --wait app-1 app-2 worker
docker compose exec -T postgres psql -qU evendrop -f /load/accounts.sql
