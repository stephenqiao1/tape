-- Detector output. Created now so phase 7 does not need a schema change on top of
-- a loaded database; nothing writes to it yet.
--
-- The narrative_* columns exist because a generated explanation is not free and not
-- reproducible: recording which model produced it and what it cost is what makes the
-- spend auditable after the fact. All three are nullable -- an alert is a fact, a
-- narrative is an optional embellishment, and most alerts will never get one.
--
-- Reversible by db/undo/U4__create_alerts.sql.

CREATE TABLE market.alerts (
    id                    bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    symbol                text     NOT NULL,
    session_date          date     NOT NULL,
    -- Message this alert fired on; joins to market.messages on the natural key.
    seq                   bigint   NOT NULL,
    timestamp_nanos       bigint   NOT NULL,
    detector_type         text     NOT NULL,
    severity              text     NOT NULL,
    -- Detector-specific evidence. jsonb rather than text so it can be queried
    -- without being parsed, and rather than columns because detectors differ.
    payload               jsonb    NOT NULL,
    narrative             text,
    narrative_model       text,
    -- Millionths of a currency unit: integer money, per AGENTS.md §4.
    narrative_cost_micros bigint,

    CONSTRAINT alerts_seq_positive CHECK (seq >= 1),
    CONSTRAINT alerts_timestamp_not_negative CHECK (timestamp_nanos >= 0),
    CONSTRAINT alerts_cost_not_negative CHECK (narrative_cost_micros IS NULL OR narrative_cost_micros >= 0),
    -- A narrative without its provenance is unauditable, so the three travel together.
    CONSTRAINT alerts_narrative_has_provenance CHECK (
        narrative IS NULL
        OR (narrative_model IS NOT NULL AND narrative_cost_micros IS NOT NULL)
    )
);

CREATE INDEX alerts_session_idx ON market.alerts (symbol, session_date, timestamp_nanos);
CREATE INDEX alerts_detector_idx ON market.alerts (detector_type, severity);
