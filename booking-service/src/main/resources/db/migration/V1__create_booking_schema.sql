CREATE TABLE bookings (
    id              UUID         PRIMARY KEY,
    user_id         VARCHAR(100) NOT NULL,
    event_id        BIGINT       NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    amount_cents    BIGINT       NOT NULL CHECK (amount_cents >= 0),
    hold_expires_at TIMESTAMPTZ  NOT NULL,
    cancel_reason   VARCHAR(40),
    -- Optimistic locking: every UPDATE does "... WHERE id = ? AND version = ?".
    -- If two writers race (payment succeeded vs. hold expired), the second one updates
    -- 0 rows, gets an OptimisticLockException, and re-reads the new state.
    version         BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_booking_status CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED'))
);

CREATE INDEX ix_bookings_user ON bookings (user_id, created_at DESC);
-- The expiry sweeper only ever looks for PENDING rows: a partial index stays tiny.
CREATE INDEX ix_bookings_pending_expiry ON bookings (hold_expires_at) WHERE status = 'PENDING';

CREATE TABLE booking_seats (
    booking_id  UUID        NOT NULL REFERENCES bookings (id),
    seat_id     BIGINT      NOT NULL,
    event_id    BIGINT      NOT NULL,
    price_cents BIGINT      NOT NULL,
    -- Mirrors the booking's status, so the unique index below can be partial.
    status      VARCHAR(20) NOT NULL,
    PRIMARY KEY (booking_id, seat_id)
);

-- THE FINAL SAFETY NET against double booking.
-- At most one ACTIVE (pending or confirmed) booking per seat per event, enforced by Postgres
-- itself. Even if Redis loses a lock (failover, eviction, a bug), a second insert for the
-- same seat fails with a unique violation. Cancelled rows are excluded, so a seat can be
-- re-sold after a hold expires.
CREATE UNIQUE INDEX ux_booking_seats_active
    ON booking_seats (event_id, seat_id)
    WHERE status IN ('PENDING', 'CONFIRMED');

-- Transactional outbox (see the outbox module).
CREATE TABLE outbox_events (
    id           BIGSERIAL     PRIMARY KEY,
    message_id   VARCHAR(64)   NOT NULL,
    aggregate_id VARCHAR(64)   NOT NULL,
    event_type   VARCHAR(100)  NOT NULL,
    topic        VARCHAR(200)  NOT NULL,
    message_key  VARCHAR(200)  NOT NULL,
    payload      JSONB         NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL,
    published_at TIMESTAMPTZ,
    attempts     INT           NOT NULL DEFAULT 0,
    last_error   VARCHAR(1000)
);
CREATE INDEX ix_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
