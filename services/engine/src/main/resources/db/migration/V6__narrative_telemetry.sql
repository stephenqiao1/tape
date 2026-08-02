-- Cost telemetry for generated narratives.
--
-- V4 anticipated three of these columns -- narrative, narrative_model, narrative_cost_micros --
-- and a cost with no token counts behind it is a number nobody can check. An invoice is priced on
-- tokens; a dashboard that records only the total cannot be reconciled against one, and cannot
-- answer the question the router exists to answer ("what would this have cost on the other
-- model?") because that answer needs the token counts, not the price they were charged at.
--
-- narrative_status is the column that makes the degraded path a first-class state rather than an
-- absence. NULL means no narration run has looked at this alert; UNAVAILABLE means one did and
-- there is a reason in narrative_detail. A viewer renders those differently, and it must, because
-- "not attempted" and "the vendor was down" are different things to a reviewer.
--
-- Reversible by db/undo/U6__narrative_telemetry.sql.

ALTER TABLE market.alerts
    ADD COLUMN narrative_status         text,
    ADD COLUMN narrative_detail         text,
    ADD COLUMN narrative_provider       text,
    ADD COLUMN narrative_tier           text,
    -- The digest of the prompt the narrative was generated from. Lets a later run tell "already
    -- explained" from "the evidence changed because a threshold moved", without re-reading the text.
    ADD COLUMN narrative_evidence_hash  text,
    ADD COLUMN narrative_input_tokens   bigint,
    ADD COLUMN narrative_output_tokens  bigint,
    ADD COLUMN narrative_latency_millis bigint,
    -- Whether this row's cost was actually incurred. False on a cache hit, which carries the
    -- original call's cost so the saving can be priced, but was not charged for.
    ADD COLUMN narrative_billed         boolean;

ALTER TABLE market.alerts
    ADD CONSTRAINT alerts_narrative_status_known CHECK (
        narrative_status IS NULL
        OR narrative_status IN ('GENERATED', 'CACHED', 'UNAVAILABLE')
    ),
    ADD CONSTRAINT alerts_narrative_tokens_not_negative CHECK (
        (narrative_input_tokens IS NULL OR narrative_input_tokens >= 0)
        AND (narrative_output_tokens IS NULL OR narrative_output_tokens >= 0)
        AND (narrative_latency_millis IS NULL OR narrative_latency_millis >= 0)
    ),
    -- Exactly the generated narratives are billed. The same invariant the Narrative record
    -- enforces in Java, stated again here because a table that can only be written by one
    -- application is a table that will one day be written by two.
    ADD CONSTRAINT alerts_narrative_billed_matches_status CHECK (
        narrative_billed IS NULL
        OR narrative_billed = (narrative_status = 'GENERATED')
    );

-- Replaces the V4 constraint, which required a model and a cost beside any narrative text. The
-- same idea, extended to the columns that make the cost checkable: text with no token counts is
-- text whose price is an assertion.
ALTER TABLE market.alerts DROP CONSTRAINT alerts_narrative_has_provenance;

ALTER TABLE market.alerts
    ADD CONSTRAINT alerts_narrative_has_provenance CHECK (
        narrative IS NULL
        OR (
            narrative_model IS NOT NULL
            AND narrative_cost_micros IS NOT NULL
            AND narrative_provider IS NOT NULL
            AND narrative_tier IS NOT NULL
            AND narrative_status IS NOT NULL
            AND narrative_input_tokens IS NOT NULL
            AND narrative_output_tokens IS NOT NULL
        )
    );

-- The cost dashboard reads a whole session's telemetry and nothing else. Partial so it costs
-- nothing on the alerts that were never narrated, which on an unnarrated session is all of them.
CREATE INDEX alerts_narrated_session_idx
    ON market.alerts (symbol, session_date)
    WHERE narrative_status IS NOT NULL;
