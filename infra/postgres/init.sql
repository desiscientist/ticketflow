-- Runs once, on the first start of an empty Postgres volume.
-- Database-per-service: each service owns its schema, and no service
-- reads another service's tables. They talk over HTTP or Kafka instead.
CREATE DATABASE event_db;
CREATE DATABASE booking_db;
CREATE DATABASE payment_db;
-- notification-service is stateless for now (it only logs/emails).
