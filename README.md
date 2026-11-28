# TicketFlow

A high-concurrency ticket booking system. Thousands of users can try to book the same seats at the same
moment, and **no seat is ever sold twice**.

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway · PostgreSQL 17 · Redis 8 · Kafka 4 (KRaft) · Docker Compose ·
JUnit 5 / Mockito / Testcontainers · k6 · Prometheus / Grafana

| Measured | Result |
|---|---|
| Concurrent users in a flash sale | **1,000** at 1,353 req/s with **0 errors** (also ran 2,000 with 0 errors) |
| Seat-hold latency at 1,000 concurrent users | p50 **4 ms**, p95 **40 ms**, p99 **96 ms** |
| 1,000 threads racing for one seat | exactly **1** winner, with or without Redis |
| Database load removed by caching | **95.5%** fewer SQL statements per read (2.375 to 0.106) |
| Redis killed mid flash sale | **0 errors, 0 double bookings** |

Details and method: [load-tests/results/RESULTS.md](load-tests/results/RESULTS.md).

---

## Architecture

```mermaid
flowchart LR
    client([Client / k6])
    subgraph edge [Edge]
        gw["API Gateway :8080<br/>JWT auth · per-user rate limit<br/>strips spoofed X-User-Id"]
    end
    subgraph services [Services]
        ev["Event Service :8081<br/>venues · events · seat map"]
        bk["Booking Service :8082<br/>Redis seat locks · state machine<br/>hold expiry · outbox"]
        pay["Payment Service :8083<br/>idempotent charges · refunds · outbox"]
        notif["Notification Service :8084<br/>de-duplicated emails"]
    end
    subgraph data [Data]
        pg[("PostgreSQL<br/>event_db · booking_db · payment_db")]
        redis[("Redis<br/>seat locks · cache · rate limits")]
        kafka{{"Kafka<br/>booking.* · payment.* · *.DLT"}}
    end

    client --> gw
    gw -->|/api/events, /api/venues| ev
    gw -->|/api/bookings| bk
    gw -. token bucket .-> redis
    bk -->|"catalog (cached)"| ev
    bk -->|SET NX PX via Lua| redis
    ev -->|cache| redis
    notif -->|dedup keys| redis
    ev --- pg
    bk --- pg
    pay --- pg
    bk ==>|outbox relay: booking.created / confirmed / cancelled| kafka
    pay ==>|outbox relay: payment.succeeded / failed| kafka
    kafka ==>|booking.created, booking.cancelled| pay
    kafka ==>|payment.*| bk
    kafka ==>|booking.*| ev
    kafka ==>|booking.confirmed / cancelled| notif
```

### One booking, end to end

```mermaid
sequenceDiagram
    autonumber
    participant U as User
    participant G as Gateway
    participant B as Booking Service
    participant R as Redis
    participant DB as booking_db
    participant K as Kafka
    participant P as Payment Service
    participant N as Notification

    U->>G: POST /api/bookings {eventId, seatIds} + JWT
    G->>G: verify JWT, rate limit, set X-User-Id
    G->>B: forward
    B->>R: Lua: all seats free? then SET NX PX (all or nothing)
    alt any seat taken
        R-->>B: taken
        B-->>U: 409 SEAT_UNAVAILABLE (~1 ms, no DB work)
    else locked
        B->>DB: one tx: booking PENDING + seats + outbox row
        B-->>U: 201 PENDING (holdExpiresAt = now + 5 min)
        B->>K: relay publishes booking.created
        K->>P: booking.created
        P->>P: claim row by idempotency key, charge gateway, record result + outbox
        P->>K: payment.succeeded / payment.failed
        K->>B: payment result
        B->>DB: CONFIRMED (or CANCELLED) + outbox, @Version check
        B->>R: confirmed: drop TTL (seat sold) / cancelled: release lock
        B->>K: booking.confirmed / booking.cancelled
        K->>N: email (de-duplicated)
    end
    Note over B,DB: No payment within 5 min: the sweeper cancels, releases the locks, puts the seats back on sale
```

| Module | Port | Responsibility |
|---|---|---|
| `api-gateway` | 8080 | Routing, JWT login/validation, roles, per-user rate limiting (Redis token bucket) |
| `event-service` | 8081 | Venues, events, seat maps, availability; Redis cache with invalidation |
| `booking-service` | 8082 | Seat holds (Redis locks), PENDING to CONFIRMED/CANCELLED, hold expiry, outbox |
| `payment-service` | 8083 | Simulated payments, idempotent by key, timeouts and retries, refunds, outbox |
| `notification-service` | 8084 | Confirmation/cancellation emails (logged), de-duplicated |
| `common` | | Event records, topic names, error format (RFC 7807), Kafka retry + DLT setup |
| `outbox` | | Transactional outbox writer + relay (auto-configured library) |

---

## Run it

**Prerequisites:** Docker Desktop (WSL 2 on Windows), Java 21. Maven is not needed (use `./mvnw`).

```bash
docker compose up -d --build        # first build takes a few minutes
docker compose ps                   # wait until the services show (healthy)
```

| What | Where |
|---|---|
| API (gateway) | http://localhost:8080 |
| Grafana dashboard | http://localhost:3000 (admin / admin), the **TicketFlow** dashboard |
| Prometheus | http://localhost:9090 (Alerts tab shows the alert rules) |
| Kafka UI (optional) | `docker compose --profile tools up -d`, then http://localhost:8090 |

### Try a booking

```bash
# 1. register (returns a JWT)
TOKEN=$(curl -s -XPOST localhost:8080/auth/register -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"correct-horse"}' | jq -r .accessToken)

# 2. browse (public)
curl -s localhost:8080/api/events | jq
curl -s localhost:8080/api/events/1/availability | jq

# 3. hold two seats
BOOKING=$(curl -s -XPOST localhost:8080/api/bookings -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"eventId":1,"seatIds":[1,2]}' | jq -r .id)

# 4. a second later: CONFIRMED (80% of payments succeed) or CANCELLED / PAYMENT_FAILED
curl -s localhost:8080/api/bookings/$BOOKING -H "Authorization: Bearer $TOKEN" | jq
docker compose logs notification-service | grep EMAIL
```

Admin endpoints (`POST /api/venues`, `POST /api/events`) need the admin account
(`admin` / `ADMIN_PASSWORD`, default `admin-password-123`; set `JWT_SECRET` and `ADMIN_PASSWORD` anywhere shared).

### Tests

```bash
./mvnw test                 # 38 unit tests, no Docker needed
./mvnw verify               # + 20 integration tests on Testcontainers (Postgres, Redis, Kafka)
./mvnw verify -Dit.local=true   # integration tests against an already-running local stack instead
```

The headline test is `booking-service/src/test/java/com/ticketflow/booking/SeatHoldConcurrencyIT.java`:
1,000 threads, one seat, exactly one winner, run once with Redis and once with Redis unreachable.

### Load tests

```bash
./load-tests/reset-data.sh && k6 run load-tests/flash-sale.js
k6 run -e LABEL=cached load-tests/browse-cache.js
```

See [load-tests/results/RESULTS.md](load-tests/results/RESULTS.md) for the full procedure and numbers.

---

## Design decisions

**1. Two layers against double booking: Redis for speed, Postgres for truth.**
A hold first locks every requested seat in Redis with one Lua script (check all, then `SET NX PX` all,
atomically), so 999 of 1,000 racing requests are rejected in about a millisecond without touching the
database. The guarantee itself comes from Postgres: a **partial unique index** on
`booking_seats(event_id, seat_id) WHERE status IN ('PENDING','CONFIRMED')`. It is stricter than "unique for
confirmed bookings": two active *holds* are impossible too, so correctness never depends on Redis.
If Redis is down, holds fail open to the database path and stay correct, just slower (tested).

**2. Locks are owned and self-expiring.**
Key `seat-lock:{eventId}:seatId`, value = booking id, TTL = hold (5 min) + 60 s grace. Release is
compare-and-delete (a plain `DEL` could free a lock someone else took after ours expired). The `{eventId}`
hash tag keeps an event's keys in one Redis Cluster slot, which multi-key Lua requires. On confirmation the
TTL is removed, so later attempts on a sold seat are still rejected in Redis. Redis runs with
`maxmemory-policy noeviction`: an evicted lock would be a silent double-booking risk.

**3. Explicit state machine with optimistic locking.**
`PENDING -> CONFIRMED | CANCELLED`, terminal states are final, enforced in the `Booking` aggregate. A
`@Version` column resolves races such as "payment succeeded" against "hold expired": the second writer
gets `OptimisticLockingFailureException`; Kafka handlers retry and then see the final state, and the sweeper
skips. A late payment never resurrects a cancelled booking; it gets refunded.

**4. Transactional outbox instead of dual writes.**
Writing to Postgres and then to Kafka can leave one without the other. Services write events to an
`outbox_events` table in the same transaction as the state change (`Propagation.MANDATORY` makes it
impossible to call outside one). A relay claims rows with `FOR UPDATE SKIP LOCKED` (safe with many
instances), publishes, and marks them. Delivery is at-least-once, so every consumer is idempotent.

**5. Every consumer is idempotent, each in the way that fits its data.**
| Consumer | Mechanism |
|---|---|
| payment-service | unique `idempotency_key` per booking + the same key sent to the gateway |
| booking-service | the state machine: a second "succeeded" for a CONFIRMED booking is a no-op |
| event-service | last-writer-wins on `occurredAt` (also handles out-of-order delivery) |
| notification-service | Redis `SET NX notification:sent:<messageId>` with a 7-day TTL |

**6. Retries, then a dead-letter topic.**
Listener failures are retried with exponential backoff (transient faults such as a DB blip or a payment
timeout), then published to `<topic>.DLT` so one poison message cannot block its partition. Bad data
(e.g. unparseable JSON) skips the retries. The DLT name is set explicitly: during development the library
default (`-dlt`) did not match the declared topics, the DLT publish failed, and a poison message blocked a
partition. That bug was found in testing and fixed (see `TicketflowKafkaAutoConfiguration`).

**7. Payments: timeouts mean "unknown", not "failed".**
The slow gateway call runs outside any DB transaction (claim, then charge, then record). A timeout is
retried with the same idempotency key, and the provider returns the original result instead of charging
again. A cancellation during an in-flight charge voids it; a payment that lands after the hold expired is
refunded.

**8. Two-level caching with correct invalidation.**
event-service caches listings, details, availability, seat maps and the seat catalogue: a tiny
per-instance Caffeine cache (L1, about 1 s for seat data) in front of Redis (L2, shared, typed JSON).
Seat changes evict both levels **after the transaction commits** (evicting before commit lets a concurrent
reader re-cache stale data). The cache interceptor runs *before* the transaction interceptor, so a hit never
borrows a DB connection.

L1 exists because of a load-test finding: when Redis slowed down, every read fell through to Postgres at
once, the 20-connection pool ran dry and about 300 requests failed. Now concurrent misses for a key share
**one** load (single flight via a shared `CompletableFuture`, which also avoids pinning virtual threads),
and after a Redis error a small circuit breaker skips Redis for 5 s. With Redis down, Postgres sees at most
about one query per key per instance per second. If the pool is still exhausted, the service answers
**503 + `Retry-After`** instead of 500.

**9. The gateway is the only door.**
JWT (HS256, 1 h) validated at the gateway; services receive `X-User-Id`, and the gateway **removes any
client-supplied copy first** (tested: a spoofed header is ignored). `/internal/**` endpoints are not routed.
Rate limits are per user (token bucket in Redis), not per IP, and fail open if Redis is down.

**10. Database per service.**
Each service owns its schema (Flyway). Services share data only through APIs and events. booking-service
reads the seat catalogue from event-service over HTTP, but caches it (it never changes), so a flash sale
calls event-service once per event, not once per booking.

## What happens when...

| Failure | Behaviour |
|---|---|
| Redis goes down | Holds fall back to the Postgres unique index (still exactly one winner, verified); reads are served from the local L1 cache with one DB query per key per second; rate limiting fails open; alert `RedisLockFallback` fires |
| DB connection pool exhausted | 503 `SERVICE_BUSY` with `Retry-After: 1` (load shedding), not a 500 |
| Kafka goes down | Bookings still succeed; events wait in the outbox table and drain on recovery (alert `OutboxBacklogGrowing`) |
| A duplicate Kafka message | Idempotent handlers (table above): no double charge, no second email, no state change |
| Messages arrive out of order | Seat map uses last-writer-wins; payment handles cancel-before-create with a tombstone row |
| Payment gateway times out | Retried with the same idempotency key (charged once); after 4 retries the message goes to the DLT and the hold expires |
| User never pays | Sweeper cancels after 5 min, releases locks, seats go back on sale, payment is voided or refunded |
| booking-service crashes mid-hold | Redis TTL frees the seats; DB transaction never committed, so no orphan booking |
| Two instances expire the same hold | `@Version` lets one win; the other skips |
| A poison message | Straight to `<topic>.DLT`; the partition keeps flowing (alert `MessagesDeadLettered`) |
| event-service is down | Holds still work for events whose catalogue booking-service has cached; otherwise 503 `CATALOG_UNAVAILABLE` |

## Trade-offs and what I would do next

- **Availability vs. invalidation churn.** During a flash sale every hold evicts that event's availability,
  so the hit ratio falls to about 72%. For a hot event, coalescing evictions (at most one per event per
  500 ms) or keeping live counters in Redis would trade a little freshness for far fewer DB reads.
- **Seat map is eventually consistent.** It lags booking-service by milliseconds, and another instance's
  L1 copy can be up to about 1 s old; the booking path is the authority and returns 409 if the map was stale.
- **At-least-once, not exactly-once.** Kafka transactions cannot span Postgres; outbox + idempotent
  consumers is the standard, simpler answer.
- **Short-lived HS256 tokens, no revocation.** Fine for one issuer; with several services issuing tokens I
  would move to RS256 + JWKS and a real identity provider (Keycloak, Auth0).
- **Single broker, single Redis, single Postgres.** Production would run 3 Kafka brokers
  (`replication.factor=3`, `min.insync.replicas=2`), Redis with replicas (and Redlock-style caveats in mind:
  the DB index is why a Redis failover cannot double-sell), and Postgres with a standby.
- **Next:** distributed tracing (OpenTelemetry) across gateway, services and Kafka; a waiting room / queue
  for extreme spikes; per-user hold limits against hoarding.

## Project layout

```
api-gateway/          Spring Cloud Gateway (WebFlux) + Spring Security
event-service/        catalogue, seat map, cache          db/migration: schema + 5,000-seat seed
booking-service/      holds, locks, state machine         scripts/*.lua: Redis lock scripts
payment-service/      idempotent payments, refunds
notification-service/ emails
common/               events, topics, errors, Kafka DLT config
outbox/               transactional outbox library
infra/                postgres init, prometheus (+ alerts), grafana (datasource + dashboard)
load-tests/           k6 scripts, reset script, results
docs/INTERVIEW.md     interview questions and answers about this project
```
