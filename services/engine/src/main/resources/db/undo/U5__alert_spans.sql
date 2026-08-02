-- Reverses V5__alert_spans.sql, back to a single firing point per alert.

DROP INDEX IF EXISTS market.alerts_session_idx;

ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_timestamp_span_ordered;
ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_span_ordered;
ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_seq_start_positive;

ALTER TABLE market.alerts DROP COLUMN IF EXISTS summary;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS timestamp_start_nanos;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS seq_start;

ALTER TABLE market.alerts RENAME CONSTRAINT alerts_timestamp_end_not_negative TO alerts_timestamp_not_negative;
ALTER TABLE market.alerts RENAME CONSTRAINT alerts_seq_end_positive TO alerts_seq_positive;
ALTER TABLE market.alerts RENAME COLUMN timestamp_end_nanos TO timestamp_nanos;
ALTER TABLE market.alerts RENAME COLUMN seq_end TO seq;

CREATE INDEX alerts_session_idx ON market.alerts (symbol, session_date, timestamp_nanos);
