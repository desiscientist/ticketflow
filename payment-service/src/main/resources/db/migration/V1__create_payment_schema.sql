CREATE TABLE payments (
    id               UUID         PRIMARY KEY,
    booking_id       UUID         NOT NULL,
    -- One key per booking ("pay-<bookingId>"). The UNIQUE constraint is what makes
    -- processing idempotent: a duplicate booking.created message can never create a second
    -- payment, and the key is also sent to the gateway so a retried charge is not billed twice.
    idempotency_key  VARCHAR(100) NOT NULL,
    amount_cents     BIGINT       NOT NULL CHECK (amount_cents >= 0),
    status           VARCHAR(20)  NOT NULL,
    failure_reason   VARCHAR(200),
    attempts         INT          NOT NULL DEFAULT 0,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_payments_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT uq_payments_booking UNIQUE (booking_id),
    CONSTRAINT ck_payment_status CHECK (status IN ('PROCESSING', 'SUCCEEDED', 'FAILED', 'REFUNDED', 'CANCELLED'))
);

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
