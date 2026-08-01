-- Reverses V1__bootstrap_schema.sql.
--
-- RESTRICT, not CASCADE: if anything still lives in market, the later undos did not
-- run and this should fail loudly rather than quietly delete data.
DROP SCHEMA IF EXISTS market RESTRICT;
DROP EXTENSION IF EXISTS timescaledb;
