package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * One model a narrative can be routed to, and what it costs.
 *
 * <p>Price is carried with the model rather than looked up, because a cost recorded against a
 * price nobody wrote down is a cost nobody can audit. The unit is <b>micros of a currency unit per
 * million tokens</b>, which makes the whole calculation integer arithmetic: a vendor page quoting
 * "$5.00 per million input tokens" becomes {@code 5_000_000}, and nothing anywhere near money is a
 * {@code double}.
 *
 * <p>Prices are an operator input, not a fact this repository can keep current. The shipped
 * defaults are Anthropic first-party API rates as published on 2026-06-24; anybody enabling this
 * against a real account should check them against the vendor's pricing page on the day they set
 * them. A wrong price here does not break anything -- it silently produces a wrong dashboard,
 * which is worse, so {@code docs/ai-architecture.md} says where to look.
 *
 * @param provider which {@link LanguageModel} implementation handles this model, matched by
 *     {@link LanguageModel#provider()}. Lower-case, e.g. {@code anthropic}, {@code openai}.
 * @param modelId the vendor's model identifier, sent on the wire verbatim.
 * @param inputMicrosPerMillionTokens price of a million input tokens, in micros.
 * @param outputMicrosPerMillionTokens price of a million output tokens, in micros.
 * @param maxOutputTokens ceiling on the reply. A narrative is two to four sentences; the headroom
 *     above that is for models that reason before answering, where the cap covers both.
 * @param effort optional provider-specific effort hint, sent only when non-blank. Not every model
 *     accepts one -- some reject the parameter outright -- so this is configuration rather than
 *     something an adapter infers, and the operator owns getting it right for the model they name.
 */
public record ModelSpec(
        String provider,
        String modelId,
        long inputMicrosPerMillionTokens,
        long outputMicrosPerMillionTokens,
        int maxOutputTokens,
        String effort) {

    /** Micros per million, the denominator of every price here. */
    private static final long PER_MILLION = 1_000_000L;

    public ModelSpec {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(effort, "effort");
        if (provider.isBlank()) {
            throw new IllegalArgumentException("provider must not be blank");
        }
        if (modelId.isBlank()) {
            throw new IllegalArgumentException("modelId must not be blank");
        }
        if (inputMicrosPerMillionTokens < 0 || outputMicrosPerMillionTokens < 0) {
            throw new IllegalArgumentException("prices must not be negative: " + modelId);
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive, got: " + maxOutputTokens);
        }
    }

    /** Whether an effort hint should be sent for this model. */
    public boolean hasEffort() {
        return !effort.isBlank();
    }

    /**
     * What a call of this shape costs, in micros.
     *
     * <p>Integer throughout, rounded half up at the final division. Truncating instead would bias
     * every alert's cost downward by up to a micro, and the dashboard's headline number is a sum
     * over hundreds of them.
     *
     * @throws IllegalArgumentException on a negative token count, which is a mis-parsed vendor
     *     response rather than a cheap call.
     */
    public long costMicros(long inputTokens, long outputTokens) {
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException(
                    "token counts must not be negative: " + inputTokens + "/" + outputTokens);
        }
        long total = inputTokens * inputMicrosPerMillionTokens + outputTokens * outputMicrosPerMillionTokens;
        return (total + PER_MILLION / 2) / PER_MILLION;
    }
}
