-- tape :: database bootstrap
--
-- Runs once, on first start of an empty data volume (docker-entrypoint-initdb.d).
-- Editing this file does NOT re-run it: drop the volume (`docker compose down -v`)
-- or ship a migration instead.
--
-- Table definitions are deliberately NOT here. Schema belongs in versioned
-- migrations owned by services/engine. This file only prepares extensions and
-- the namespace they live in.

CREATE EXTENSION IF NOT EXISTS timescaledb;

-- All market data lives here; the public schema stays empty.
CREATE SCHEMA IF NOT EXISTS market;

-- Timestamps are stored and compared in UTC, always.
DO $$
BEGIN
  EXECUTE format('ALTER DATABASE %I SET timezone TO %L', current_database(), 'UTC');
END
$$;
