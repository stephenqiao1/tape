-- Reverses V2__create_messages_hypertable.sql.
--
-- The compression policy is a background job owned by the hypertable, so it is
-- removed before the table rather than left orphaned. The integer-now function is
-- referenced by the hypertable and can only be dropped once the table is gone.
SELECT remove_compression_policy('market.messages', if_exists => true);
DROP TABLE IF EXISTS market.messages;
DROP FUNCTION IF EXISTS market.session_end_nanos();
