-- Seed data: one venue with 5,000 seats (5 sections x 20 rows x 50 seats),
-- and three events on sale there. Generated in SQL so it takes milliseconds.

INSERT INTO venues (id, name, city) VALUES (1, 'TicketFlow Arena', 'Bengaluru');

INSERT INTO seats (venue_id, section, seat_row, seat_number)
SELECT 1, s.section, r, n
FROM (VALUES ('A'), ('B'), ('C'), ('D'), ('E')) AS s (section),
     generate_series(1, 20) AS r,
     generate_series(1, 50) AS n;

INSERT INTO events (id, venue_id, name, category, starts_at) VALUES
    (1, 1, 'Neon Skyline: Flash Sale Night', 'CONCERT', now() + INTERVAL '30 days'),
    (2, 1, 'Orbital: Premiere Screening',    'MOVIE',   now() + INTERVAL '14 days'),
    (3, 1, 'City Derby Final',               'SPORTS',  now() + INTERVAL '45 days');

-- Section A is closest to the stage, so it costs the most (prices in cents).
INSERT INTO event_seats (event_id, seat_id, price_cents)
SELECT e.id, s.id,
       CASE s.section
           WHEN 'A' THEN 15000
           WHEN 'B' THEN 10000
           WHEN 'C' THEN 7500
           WHEN 'D' THEN 5000
           ELSE 2500
       END
FROM events e
JOIN seats s ON s.venue_id = e.venue_id;

-- Explicit ids were used above, so move the sequences past them.
SELECT setval('venues_id_seq', (SELECT max(id) FROM venues));
SELECT setval('events_id_seq', (SELECT max(id) FROM events));
