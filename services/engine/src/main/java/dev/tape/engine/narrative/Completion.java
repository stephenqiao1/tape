package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * What a provider returned, in the only three quantities that matter downstream.
 *
 * <p>Token counts come from the vendor's own usage report rather than being estimated locally.
 * Estimating them would put a number in a cost dashboard that no invoice will ever agree with,
 * and a cost dashboard that disagrees with the invoice is worse than none.
 *
 * @param text the reply. Never blank -- an adapter that receives a blank reply raises
 *     {@link LanguageModelException} instead, so this type cannot carry a narrative that says
 *     nothing.
 * @param inputTokens as reported by the provider.
 * @param outputTokens as reported by the provider. Includes any tokens the model spent reasoning
 *     before answering, because the invoice does.
 * @param latencyMillis wall-clock round trip, measured by the adapter that made the call.
 */
public record Completion(String text, long inputTokens, long outputTokens, long latencyMillis) {

    public Completion {
        Objects.requireNonNull(text, "text");
        if (text.isBlank()) {
            throw new IllegalArgumentException("a completion with no text is a failure, not a result");
        }
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("token counts must not be negative");
        }
        if (latencyMillis < 0) {
            throw new IllegalArgumentException("latencyMillis must not be negative");
        }
    }
}
