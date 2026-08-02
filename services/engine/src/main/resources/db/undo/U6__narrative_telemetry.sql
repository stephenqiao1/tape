-- Reverses V6__narrative_telemetry.sql, back to a cost with no token counts behind it.

DROP INDEX IF EXISTS market.alerts_narrated_session_idx;

ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_narrative_has_provenance;
ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_narrative_billed_matches_status;
ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_narrative_tokens_not_negative;
ALTER TABLE market.alerts DROP CONSTRAINT IF EXISTS alerts_narrative_status_known;

ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_billed;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_latency_millis;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_output_tokens;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_input_tokens;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_evidence_hash;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_tier;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_provider;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_detail;
ALTER TABLE market.alerts DROP COLUMN IF EXISTS narrative_status;

-- V4's constraint, restored verbatim.
ALTER TABLE market.alerts
    ADD CONSTRAINT alerts_narrative_has_provenance CHECK (
        narrative IS NULL
        OR (narrative_model IS NOT NULL AND narrative_cost_micros IS NOT NULL)
    );
