#!/usr/bin/env bash
# Puts every seat back on sale before a load test (Docker Compose stack).
# Keeps users and the admin account; clears bookings, payments, seat locks and caches.
set -euo pipefail
cd "$(dirname "$0")/.."

psql() { docker compose exec -T postgres psql -U "${POSTGRES_USER:-ticketflow}" -v ON_ERROR_STOP=1 -q "$@"; }

psql -d booking_db -c "TRUNCATE booking_seats, bookings, outbox_events"
psql -d payment_db -c "TRUNCATE payments, outbox_events"
psql -d event_db   -c "UPDATE event_seats SET status = 'AVAILABLE', booking_id = NULL, status_updated_at = 'epoch'"

# Delete seat locks and cached pages, keep user:* and rate-limiter keys.
docker compose exec -T redis redis-cli EVAL \
  "local n = 0 for _, p in ipairs(ARGV) do for _, k in ipairs(redis.call('KEYS', p)) do redis.call('DEL', k) n = n + 1 end end return n" \
  0 'seat-lock:*' 'ticketflow:*'

echo "Data reset: all seats available."
