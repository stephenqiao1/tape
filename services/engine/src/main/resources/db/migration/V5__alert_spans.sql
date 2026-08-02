-- An alert is a claim about a span of the session, not about a single message.
--
-- V4 recorded one seq and one timestamp: the message the detector fired on. That is the *end* of
-- a pattern -- the cancellation that completed a layering sequence, the print that completed a
-- reversal -- and sending a reviewer there drops them at the end of the story. Every rule in
-- dev.tape.engine.surveillance reports the whole implicated range so the viewer can seek to the
-- start and watch it happen.
--
-- The old columns are renamed rather than kept alongside the new ones: seq would have been exactly
-- equal to seq_end forever, and a redundant column is a column that eventually disagrees.
--
-- Reversible by db/undo/U5__alert_spans.sql.

ALTER TABLE market.alerts RENAME COLUMN seq TO seq_end;
ALTER TABLE market.alerts RENAME COLUMN timestamp_nanos TO timestamp_end_nanos;
ALTER TABLE market.alerts RENAME CONSTRAINT alerts_seq_positive TO alerts_seq_end_positive;
ALTER TABLE market.alerts RENAME CONSTRAINT alerts_timestamp_not_negative TO alerts_timestamp_end_not_negative;

-- Nullable, backfilled, then made NOT NULL, so this migration is correct on a table that already
-- has rows as well as on the empty one it will actually meet.
ALTER TABLE market.alerts ADD COLUMN seq_start bigint;
ALTER TABLE market.alerts ADD COLUMN timestamp_start_nanos bigint;

UPDATE market.alerts SET seq_start = seq_end, timestamp_start_nanos = timestamp_end_nanos;

ALTER TABLE market.alerts ALTER COLUMN seq_start SET NOT NULL;
ALTER TABLE market.alerts ALTER COLUMN timestamp_start_nanos SET NOT NULL;

ALTER TABLE market.alerts ADD CONSTRAINT alerts_seq_start_positive CHECK (seq_start >= 1);
ALTER TABLE market.alerts ADD CONSTRAINT alerts_span_ordered CHECK (seq_end >= seq_start);
ALTER TABLE market.alerts ADD CONSTRAINT alerts_timestamp_span_ordered
    CHECK (timestamp_end_nanos >= timestamp_start_nanos);

-- The one-line human summary the detector produced. Stored rather than rebuilt on read, because
-- rebuilding it would mean a second copy of every rule's phrasing living in the reader -- free to
-- drift from the rule that actually fired. Distinct from narrative_*, which is for generated prose
-- and carries a cost and a model with it.
ALTER TABLE market.alerts ADD COLUMN summary text;
UPDATE market.alerts SET summary = '' WHERE summary IS NULL;
ALTER TABLE market.alerts ALTER COLUMN summary SET NOT NULL;

-- A viewer lists and seeks by where a pattern *began*, so that is the ordering column.
DROP INDEX IF EXISTS market.alerts_session_idx;
CREATE INDEX alerts_session_idx ON market.alerts (symbol, session_date, timestamp_start_nanos);
