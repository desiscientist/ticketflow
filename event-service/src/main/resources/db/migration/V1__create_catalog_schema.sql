-- Physical places and their physical seats. A venue's seats never change per event.
CREATE TABLE venues (
    id         BIGSERIAL PRIMARY KEY,
    name       VARCHAR(200) NOT NULL,
    city       VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE seats (
    id          BIGSERIAL PRIMARY KEY,
    venue_id    BIGINT      NOT NULL REFERENCES venues (id),
    section     VARCHAR(20) NOT NULL,
    seat_row    INT         NOT NULL,
    seat_number INT         NOT NULL,
    CONSTRAINT uq_seat_position UNIQUE (venue_id, section, seat_row, seat_number)
);

CREATE TABLE events (
    id         BIGSERIAL PRIMARY KEY,
    venue_id   BIGINT       NOT NULL REFERENCES venues (id),
    name       VARCHAR(200) NOT NULL,
    category   VARCHAR(20)  NOT NULL,
    starts_at  TIMESTAMPTZ  NOT NULL,
    status     VARCHAR(20)  NOT NULL DEFAULT 'ON_SALE',
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_event_category CHECK (category IN ('CONCERT', 'MOVIE', 'SPORTS', 'THEATRE', 'FLIGHT')),
    CONSTRAINT ck_event_status CHECK (status IN ('ON_SALE', 'SOLD_OUT', 'CANCELLED', 'COMPLETED'))
);

-- Listing query: "upcoming events, optionally by category, soonest first".
CREATE INDEX ix_events_starts_at ON events (starts_at);
CREATE INDEX ix_events_category_starts_at ON events (category, starts_at);

-- One row per (event, seat): the price, plus a DISPLAY copy of the seat status.
-- booking-service is the authority on who holds a seat; this table is updated from its
-- Kafka events and may lag by milliseconds. status_updated_at implements last-writer-wins,
-- so an old message that arrives late can never overwrite a newer status.
CREATE TABLE event_seats (
    event_id          BIGINT      NOT NULL REFERENCES events (id),
    seat_id           BIGINT      NOT NULL REFERENCES seats (id),
    price_cents       BIGINT      NOT NULL CHECK (price_cents >= 0),
    status            VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE',
    booking_id        UUID,
    status_updated_at TIMESTAMPTZ NOT NULL DEFAULT 'epoch',
    PRIMARY KEY (event_id, seat_id),
    CONSTRAINT ck_event_seat_status CHECK (status IN ('AVAILABLE', 'HELD', 'BOOKED'))
);
