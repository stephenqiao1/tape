package dev.tape.engine.narrative;

/**
 * Which class of model an alert is worth.
 *
 * <p>Two tiers, not five. The router's whole value is that its decision can be defended in one
 * sentence, and a five-tier ladder is a ladder whose middle rungs nobody can justify.
 */
public enum ModelTier {

    /**
     * An isolated finding a small fast model can render faithfully: one rule, a short span, a
     * handful of orders.
     */
    SIMPLE,

    /**
     * Several rules over the same stretch, a long span, or a large cast of orders -- the cases
     * where a cheap model produces something fluent and wrong.
     */
    COMPLEX
}
