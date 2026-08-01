-- Extension and namespace. Idempotent, because infra/init/001_init.sql already does
-- this for the compose database and a Testcontainers instance starts with neither.
--
-- Reversible by db/undo/U1__bootstrap_schema.sql.

CREATE EXTENSION IF NOT EXISTS timescaledb;

CREATE SCHEMA IF NOT EXISTS market;
