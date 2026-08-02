package dev.tape.engine.narrative;

/**
 * How a narrative came to be, or why it did not.
 *
 * <p>Three states rather than a nullable string, because "there is no narrative" is a state a
 * viewer has to render, not an absence it can ignore. The product works without the model: an
 * alert with {@link #UNAVAILABLE} still shows its severity, its span, and its full structured
 * evidence, and the reviewer can still click it and watch the book. Losing the prose costs a
 * paragraph, not a feature.
 */
public enum NarrativeStatus {

    /** A provider was called and answered. This is the only state that costs money. */
    GENERATED,

    /**
     * The same evidence had been explained already and the text was reused. Carries the original
     * call's token counts and cost so the dashboard can price what the cache avoided, but is not
     * billed.
     */
    CACHED,

    /**
     * No text. The detail says why -- no provider configured, generation disabled, the vendor was
     * unreachable, rate limited, or declined. Not an error: the alert stands on its own.
     */
    UNAVAILABLE
}
