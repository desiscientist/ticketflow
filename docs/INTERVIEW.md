# TicketFlow: interview prep

Questions an SDE 2 interviewer is likely to ask about this project, with answers grounded in what the code
actually does and what was measured. Practise saying them out loud in about 60-90 seconds each.

---

## Concurrency and correctness

**1. How do you guarantee a seat is never sold twice?**
Two layers. The fast layer is Redis: a Lua script checks every requested seat and, only if all are free,
sets each lock with `SET NX PX` (value = booking id, TTL = hold + grace). Redis runs scripts atomically, so
the check-and-set can't interleave. The guarantee is Postgres: a partial unique index on
`booking_seats(event_id, seat_id) WHERE status IN ('PENDING','CONFIRMED')`. Even if Redis loses a lock, the
second insert fails. I proved it with a test that releases 1,000 threads at once on one seat: exactly one
success and 999 conflicts, and the same result with Redis unreachable.

**2. Then why use Redis at all?**
Performance and protecting the database. Without Redis, every one of the 1,000 racing requests becomes a
DB transaction that blocks on the same index entry. With Redis, 999 are rejected in about a millisecond and
only one reaches Postgres. In the load test, 45,369 of 49,570 hold attempts were rejected and the seat-hold
p99 stayed at 96 ms with 1,000 concurrent users.

**3. Why a Lua script instead of SET NX per seat?**
Multi-seat bookings must be all-or-nothing. With separate SET NX calls, two users wanting seats {1,2} and
{2,1} could each get one seat and both fail, or one could be left holding a partial set that it then has
to clean up. The script checks all seats and then takes all, atomically. I sort seat ids too, for
deterministic key order.

**4. What happens if the Redis lock expires while the user is still paying?**
The TTL is hold time plus a 60 s grace, and the booking row stays PENDING until the sweeper cancels it, so
the unique index keeps blocking other buyers even if the Redis key vanished. A payment that arrives while the
row is still PENDING is honoured; one that arrives after cancellation is refunded.

**5. Why compare-and-delete when releasing a lock?**
If my TTL expired and someone else took the seat, a plain DEL would delete their lock and let a third user
in. The release script deletes only if the value is still my booking id.

**6. What about Redlock and Redis failover?**
A single-node Redis lock can be lost on failover (the replica may not have the key). That's exactly why the
lock is an optimisation and not the source of truth: losing it can't double-sell because Postgres enforces
uniqueness. I'd rather lean on the database than on Redlock's timing assumptions.

**7. Optimistic vs. pessimistic locking: where do you use which, and why?**
Optimistic (`@Version`) on bookings: conflicts are rare (payment result vs. hold expiry) and I don't want
to hold row locks across the system. The loser gets an exception and retries or skips. Pessimistic
(`SELECT ... FOR UPDATE`) on the payment row: the "charge finished" and "booking cancelled" handlers must be
strictly serialised to decide correctly between "record success" and "refund", and the critical section is
tiny. The outbox relay uses `FOR UPDATE SKIP LOCKED` so several relays never block each other.

**8. How does hold expiry work, and is it safe with multiple instances?**
A scheduled sweeper finds PENDING bookings past `hold_expires_at` (partial index, so the query is cheap) and
cancels each in its own transaction. With two instances, both may pick the same booking; optimistic locking
lets one win and the other skips. Cancelling writes `booking.cancelled` to the outbox and releases the Redis
locks after commit.

**9. Why release Redis locks after commit, not before?**
If I released first and the transaction then rolled back, Redis would say the seat is free while Postgres
still has it PENDING. After-commit ordering means Redis is never more permissive than the database.

## Messaging

**10. Why the outbox pattern? What breaks without it?**
"Save to DB, then send to Kafka" is a dual write. A crash between the two leaves a booking with no payment
ever started, or the reverse (an event for a booking that rolled back). With the outbox, the event row is
inserted in the same transaction as the booking, and a relay publishes it afterwards. Kafka being down only
delays events; it never loses them.

**11. What delivery guarantee do you get? How do consumers cope?**
At-least-once: if the relay crashes after Kafka acks but before marking the row, it republishes. So every
consumer is idempotent: payment by a unique idempotency key, booking via its state machine, event-service
via last-writer-wins timestamps, notification via a Redis SET NX on the message id. I tested it by replaying
40 published messages: zero extra charges, zero extra emails.

**12. Why not Kafka exactly-once / transactions?**
Kafka transactions are exactly-once only within Kafka (consume, process, produce). My state lives in Postgres,
and Kafka transactions can't span it. Outbox plus idempotent consumers gives the same effective result with
less coupling.

**13. How do you handle message ordering?**
Messages are keyed by booking id, so one booking's events stay in one partition, in order. Across bookings
there's no global order (and the outbox relay can reorder slightly), so the seat map uses last-writer-wins on
`occurredAt`: an old "cancelled" arriving after a newer "held" is ignored. Payment handles
"cancelled before created" with a tombstone row so it never charges a cancelled booking.

**14. Tell me about a bug you found.**
Two real ones. First, I assumed Spring Kafka's dead-letter topic is `<topic>.DLT`; in Spring Kafka 3 the
default is `-dlt`. With broker auto-create off, the DLT publish failed, the poison message was redelivered
forever, and it blocked its whole partition: a payment sat behind it until its hold expired. I found it via
consumer-group lag, fixed it by naming the DLT explicitly, and added an alert on dead letters. Second, while
writing a concurrency test for payments, I realised that two consumers processing the same message during a
rebalance could make the second one refund a valid payment, because it treated "already SUCCEEDED" as "was
cancelled". I split those cases and the test now proves 20 concurrent duplicates charge once and refund nothing.

**15. How do retries and the DLT work?**
`DefaultErrorHandler` with exponential backoff (1 s, 2 s, 4 s, 8 s for payments) for transient failures,
then `DeadLetterPublishingRecoverer` to `<topic>.DLT`, same partition. Non-retryable errors (bad JSON,
`IllegalArgumentException`) go straight to the DLT. I set `max.poll.records=20` on payments so a batch of
slow charges can't exceed `max.poll.interval.ms` and trigger a rebalance storm.

## Payments

**16. How do you make payments idempotent?**
The payment row has a unique `idempotency_key` (`pay-<bookingId>`), and the same key goes to the gateway.
The flow is claim (insert PROCESSING) in one transaction, charge with no transaction open, then record the
result plus an outbox event in a second transaction. A redelivered message finds a finished row and stops.

**17. The gateway call times out. Did the customer get charged?**
Unknown, and you must treat it as unknown. I throw a retryable exception; the retry calls the gateway with
the same key and gets the original result (that's the provider's idempotency contract), so the customer is
charged at most once. Tested: two attempts, one real charge. If retries run out, the message goes to the DLT,
the hold expires, and `booking.cancelled` voids or refunds the payment.

**18. Why keep the HTTP call outside the transaction?**
A 2-second call inside a transaction holds a DB connection for 2 seconds. Under load the pool (20-30
connections) would drain and everything else would queue.

## Caching

**19. What do you cache and how do you invalidate it?**
event-service caches listings, event details, availability, the seat map and the seat catalogue in Redis.
Seat changes arrive over Kafka; after the DB transaction commits I evict that event's seat map and
availability. New events evict the listing pages. TTLs are only a safety net. Result: 95.5% fewer SQL
statements per read (2.375 to 0.106), p50 from 22.7 ms to 3.7 ms.

**20. Why evict after commit?**
If you evict before commit, a reader can miss the cache, read the old row (the new one isn't committed yet)
and put the stale value back, where it stays until the TTL expires.

**21. Cache stampede: what is it and how do you handle it?**
When a hot key expires, hundreds of requests miss at once and all hit the DB. `@Cacheable(sync = true)` lets
one thread per instance rebuild while the others wait for that value. Across many instances you'd add a short
distributed lock or "refresh ahead" for very hot keys.

**22. What's the weakness of your caching under a flash sale?**
Every hold evicts that event's availability, so during the sale the hit ratio drops to about 72%. Options:
coalesce evictions per event (at most one per 500 ms), keep live per-section counters in Redis with
`INCR/DECR`, or accept a 1-2 s TTL for availability since the booking path is authoritative anyway.

**23. Redis is down: what happens to reads?** (a load-test finding)
My first version treated a Redis error as a cache miss and went to Postgres. Correct, but in a 500-user
demo where Redis slowed down, ~300 availability reads/s hit Postgres at once, the 20-connection pool ran
dry and 281 requests got HTTP 500. The fix: a tiny per-instance Caffeine cache (1 s TTL for seat data) in
front of Redis with single-flight loading (concurrent misses share one CompletableFuture, which also avoids
pinning virtual threads on Java 21's synchronized blocks), a 5 s circuit breaker that skips Redis after an
error, and 503 + Retry-After when the pool is still exhausted. Re-tested by killing Redis mid-sale: 0 errors,
0 double bookings, 49,826 reads served locally against 2,776 DB loads. A unit test also caught an overflow
bug in my breaker (`nanoTime() - Long.MIN_VALUE`) that would have bypassed Redis forever.

**23b. What did you NOT fix?**
During the outage p95 rose to ~1.6 s because the gateway rate limiter and the seat-lock client still wait
for Redis connection timeouts. They need the same circuit breaker; correctness was never affected.

## API and security

**24. How does authentication flow through the system?**
The gateway issues and validates HS256 JWTs (subject, roles, 1 h expiry). After validation it removes any
incoming `X-User-Id`/`X-User-Roles` headers and sets them from the token. Services trust only those headers
and are not reachable from outside in production. I tested that a spoofed `X-User-Id` is ignored.

**25. How does your rate limiter work and why per user?**
Spring Cloud Gateway's RedisRateLimiter: a token bucket per (route, user) updated by a Lua script, so all
gateway instances share one budget. Bookings get 5/s with a burst of 10. Per user, because thousands of fans
can share one carrier IP, and bots can rotate IPs. It fails open if Redis is down.

**26. How do you report errors?**
RFC 7807 Problem Details everywhere, with a stable machine-readable `code` (`SEAT_UNAVAILABLE`,
`VALIDATION_FAILED`, ...) and, for validation, every bad field. Unexpected exceptions become a generic 500;
the stack trace stays in the logs.

## Performance and operations

**27. Walk me through your load test and results.**
k6, through the gateway with real JWTs and rate limits. Up to 1,000 users arrive within 10 s; each reads
availability, tries to hold 1-2 seats (70% aim at the same 200 seats), and thinks for about 1 s. Warm-up,
reset data, then measure. At 1,000 users: 1,353 req/s, hold p50/p95/p99 = 4/40/96 ms, 0% errors, 0 seats
double-held. At 2,000 users the laptop's CPU saturated: throughput plateaued at about 1,486 req/s and p99 rose
to 2.9 s, still with no errors.

**28. Your first run had a 4-second p99 but later runs didn't. Why?**
Cold JVMs: no JIT compilation yet, connection pools still opening, empty caches. The fix is methodology:
warm up, reset data, then measure. I also checked server-side metrics first (booking-service's own hold
time was about 80 ms while clients saw seconds) to make sure I wasn't hiding a real bottleneck.

**29. Where is the bottleneck and how would you scale?**
On one laptop it's CPU, shared by k6 and every component. In production: scale gateway and services
horizontally (they're stateless; the sweeper and relay are multi-instance safe), partition Kafka by booking
id, add Postgres read replicas for catalogue reads, and shard seat locks by event across a Redis Cluster
(the `{eventId}` hash tag already supports that). For extreme spikes, add a waiting room that admits users
at a controlled rate.

**30. What do you monitor?**
A Grafana dashboard with: holds per second by outcome, seat-hold p50/p95/p99, lock contention ratio, Kafka
consumer lag per service/topic, outbox backlog, payments by outcome, dead letters, gateway rate/latency per
route, cache hit ratio, SQL statements per second, and DB pool waiters. Alerts cover a service down, dead
letters, a growing outbox, high lag, high p99, and Redis lock fallback.

---

## Resume bullets

Measured numbers and the repo link are filled in.

- Built **TicketFlow**, a ticket-booking platform of 5 Spring Boot microservices (Java 21, Kafka, PostgreSQL,
  Redis), that sustained **1,000 concurrent users at 1,353 req/s with a p99 seat-hold latency of 96 ms and
  0% errors** in k6 flash-sale tests.
- Guaranteed **zero double bookings** with atomic Redis Lua seat locks backed by a PostgreSQL partial unique
  index; a 1,000-thread race test yields exactly one winner **even with Redis down**.
- Made the event pipeline reliable with a **transactional outbox, idempotent consumers, retries and
  dead-letter topics**; replaying duplicate messages produced 0 duplicate charges and 0 duplicate emails.
- Cut database load **by 95.5%** (2.375 to 0.106 SQL statements per request) and p50 read latency 6x with
  Redis caching and after-commit invalidation; added Prometheus/Grafana dashboards and alerts for lock
  contention and Kafka consumer lag. **github.com/desiscientist/ticketflow · November 2026**

### Numbers to note

| | Value |
|---|---|
| Peak concurrent booking users handled | 1,000 sustained (2,000 tested, 0 errors) |
| p99 booking (seat-hold) latency | 96 ms at 1,000 concurrent users |
| Drop in database load from caching | 95.5% fewer SQL statements per read request |
| Requests per second in the k6 test | 1,353 req/s at 1,000 users (peak 1,486 req/s at 2,000) |
| GitHub link and month finished | https://github.com/desiscientist/ticketflow · November 2026 |

These were measured natively on one laptop. If you re-run in Docker after setup, update the numbers with
your own results so they match what you can demonstrate.
