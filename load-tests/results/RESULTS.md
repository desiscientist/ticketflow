# Load-test results

Measured on **2026-11-27** on a single laptop (AMD Ryzen 5 5600H, 6 cores / 12 threads, 16 GB RAM, Windows 11).
Everything ran on that one machine at the same time: k6, the 5 Spring Boot services (Java 21), PostgreSQL 17,
Redis 8 and Kafka 4.1, natively (not in Docker). On a real deployment the load generator and each component would have their own
hardware, so treat these as a **lower bound**.

Method for every run: start the services, run a warm-up (JIT compilation, connection pools, caches),
**reset the data** (`load-tests/reset-data.sh`), then run the measured test.

## 1. Flash sale (`flash-sale.js`)

Each virtual user is a separate logged-in user going through the gateway (JWT + per-user rate limit). One
iteration = read availability, try to hold 1-2 seats, think ~1 s. 70% of attempts target the same 200
front-row seats, so lock contention is extreme by design.

| Metric | 1,000 concurrent users | 2,000 concurrent users |
|---|---|---|
| Requests | 100,141 | 130,277 |
| Throughput | **1,353 req/s** | 1,486 req/s (saturated) |
| Seat-hold latency p50 / p95 / p99 | **4 / 40 / 96 ms** | 80 / 1,221 / 2,864 ms |
| All requests p50 / p95 / p99 | 3.8 / 49 / 98 ms | 81 / 1,215 / 2,865 ms |
| Hold attempts | 49,570 | 64,138 |
| Seats held | 4,201 | 4,094 |
| Rejected: seat already taken (409) | 45,369 | 60,044 |
| Error rate (5xx / timeouts) | **0.000%** | **0.000%** |
| Seats held or sold twice (checked in Postgres) | **0** | **0** |

Throughput includes the setup phase (registering 1,000-2,000 users with BCrypt), so the steady-state rate
is higher than shown. At 2,000 users the laptop's CPU was the bottleneck (~95% in total): throughput
stopped growing and queueing pushed the tail latency up, yet nothing failed and no seat was double-sold.

## 2. Caching (`browse-cache.js`)

Read-heavy browsing (event list, event details, availability, seat map) at a fixed 400 req/s for 30 s,
through the gateway. "SQL statements" are counted by event-service itself (Hibernate statistics), so they
are exactly the queries that reached Postgres.

| Metric | Cache off (`CACHE_TYPE=none`) | Cache on (Redis) | Change |
|---|---|---|---|
| SQL statements | 28,497 | 1,275 | |
| SQL statements per request | 2.375 | **0.106** | **-95.5%** |
| Latency p50 | 22.7 ms | 3.7 ms | 6.1x faster |
| Latency p95 | 190.8 ms | 35.6 ms | 5.4x faster |
| Cache hit ratio | n/a | 98.6% | |
| Error rate | 0% | 0% | |

Under flash-sale traffic the hit ratio drops to ~72%, because every hold changes seat status and evicts
that event's cached availability (see "Trade-offs" in the main README).

## 3. Correctness under concurrency (JUnit + Testcontainers)

`SeatHoldConcurrencyIT`: **1,000 threads** released at the same instant try to hold the same seat.
Result: exactly **1** success, **999** `SEAT_UNAVAILABLE`, exactly 1 active row in Postgres, exactly 1
`booking.created` outbox event. The same test with Redis unreachable (database guard only) gives the same
result.

## 4. Redis outage during a flash sale

A first 500-user demo run (Redis on this laptop briefly slowed down) failed **281 requests with HTTP 500**:
every cache read fell through to Postgres at once and event-service's 20-connection pool ran dry. Fix:
a per-instance Caffeine L1 cache with single-flight loading in front of Redis, a 5 s circuit breaker for
Redis, and 503 + `Retry-After` when the pool is exhausted. Re-test, harsher: 500 users for 2.5 minutes,
**Redis killed 60 s in and restarted 51 s later**.

| Metric | Before the fix (Redis slow) | After the fix (Redis killed) |
|---|---|---|
| Error rate (5xx / timeouts) | 0.376% (281 x HTTP 500) | **0.000%** |
| Seats held or sold twice | 0 | **0** |
| Holds decided by the Postgres index alone (Redis down) | n/a | 9,960 |
| Availability reads: local L1 hits / DB loads | n/a | 49,826 / 2,776 |
| Hold latency p50 / p95 / p99 | 4.8 / 932 / 2,765 ms | 5.8 / 1,627 / 1,664 ms |

The p95/p99 come from the outage window: the gateway rate limiter and the seat-lock client still wait for
Redis connection timeouts. Next step: the same circuit breaker there.

## Reproduce

```bash
docker compose up -d --build
k6 run -e PEAK_VUS=200 -e USERS=200 load-tests/flash-sale.js   # warm-up
./load-tests/reset-data.sh
k6 run load-tests/flash-sale.js                                 # 1,000 users
k6 run -e LABEL=cached load-tests/browse-cache.js
CACHE_TYPE=none docker compose up -d event-service             # restart without cache
k6 run -e LABEL=uncached load-tests/browse-cache.js
docker compose up -d event-service                              # cache back on
```

Docker on Windows/macOS adds a VM layer, so expect somewhat different numbers from the native run above.
