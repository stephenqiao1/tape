package dev.tape.engine.api;

import dev.tape.engine.narrative.Narrative;
import dev.tape.engine.narrative.NarrativeCost;

/**
 * One alert's explanation as the viewer sees it.
 *
 * <p>The telemetry travels with the text rather than only in the aggregate, because a reviewer
 * looking at a sentence should be able to see which model wrote it without leaving the row. A
 * narrative is the least trustworthy thing on the screen -- everything else was computed by a rule
 * -- and the provenance is what lets somebody weigh it.
 *
 * @param status {@code GENERATED}, {@code CACHED} or {@code UNAVAILABLE}. The viewer renders all
 *     three; the third is a first-class state, not an absence to hide.
 * @param text the explanation. Empty when unavailable.
 * @param detail why there is none. Empty otherwise.
 * @param provider which vendor answered. Empty when none did.
 * @param model the vendor's model identifier.
 * @param tier which routing tier chose it, {@code SIMPLE} or {@code COMPLEX}.
 * @param inputTokens as the provider reported.
 * @param outputTokens as the provider reported.
 * @param latencyMillis the round trip. Zero for a cache hit -- there was no call.
 * @param costMicros millionths of a currency unit. Integer money per {@code AGENTS.md} §4; the
 *     client formats it and never does arithmetic on a float.
 * @param billed whether this narrative was actually charged for.
 */
public record NarrativeView(
        String status,
        String text,
        String detail,
        String provider,
        String model,
        String tier,
        long inputTokens,
        long outputTokens,
        long latencyMillis,
        long costMicros,
        boolean billed) {

    public static NarrativeView of(Narrative narrative) {
        NarrativeCost cost = narrative.cost();
        return new NarrativeView(
                narrative.status().name(),
                narrative.text(),
                narrative.detail(),
                cost.provider(),
                cost.modelId(),
                cost.tier().name(),
                cost.inputTokens(),
                cost.outputTokens(),
                cost.latencyMillis(),
                cost.costMicros(),
                cost.billed());
    }
}
