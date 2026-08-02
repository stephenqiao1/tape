package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * What one narrative cost, and what it was routed to.
 *
 * <p>Recorded for every narrative including the ones that cost nothing, because the interesting
 * numbers are all comparisons: what the cache avoided, and what the frontier model would have
 * charged. Both need the token counts of calls that were never billed, so a record that only
 * existed when money changed hands could not produce either.
 *
 * @param provider which vendor answered, matching {@link LanguageModel#provider()}.
 * @param modelId the vendor's model identifier.
 * @param tier which routing tier chose it.
 * @param inputTokens as the provider reported. Zero when nothing was sent.
 * @param outputTokens as the provider reported, including any spent reasoning before answering.
 * @param latencyMillis the round trip. Zero for a cache hit or an unavailable narrative, neither
 *     of which made a call.
 * @param costMicros what the call cost at {@link ModelSpec}'s prices. For a cache hit this is the
 *     cost the original call incurred -- what the reuse avoided -- not a second charge.
 * @param billed whether this cost was actually incurred by this narrative. Summing over
 *     {@code billed} gives the spend; summing over the rest gives what the cache saved.
 */
public record NarrativeCost(
        String provider,
        String modelId,
        ModelTier tier,
        long inputTokens,
        long outputTokens,
        long latencyMillis,
        long costMicros,
        boolean billed) {

    public NarrativeCost {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(tier, "tier");
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("token counts must not be negative");
        }
        if (latencyMillis < 0) {
            throw new IllegalArgumentException("latencyMillis must not be negative");
        }
        if (costMicros < 0) {
            throw new IllegalArgumentException("costMicros must not be negative");
        }
    }

    /** What this narrative's token counts would have cost at another model's prices. */
    public long costAtMicros(ModelSpec other) {
        return other.costMicros(inputTokens, outputTokens);
    }

    /** The same telemetry, marked as reused rather than paid for. */
    public NarrativeCost asCacheHit() {
        return new NarrativeCost(provider, modelId, tier, inputTokens, outputTokens, 0L, costMicros, false);
    }

    /** A narrative that never reached a provider: routed, then not called. */
    public static NarrativeCost notCalled(RoutingDecision decision) {
        return new NarrativeCost(
                decision.model().provider(), decision.model().modelId(), decision.tier(), 0L, 0L, 0L, 0L, false);
    }
}
