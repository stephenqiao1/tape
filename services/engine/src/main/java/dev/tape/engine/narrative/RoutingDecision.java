package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * Which model an alert was sent to, and why.
 *
 * <p>The reason is not decoration. The router exists to spend less money than sending everything to
 * the frontier model, and that claim is only worth anything if each individual decision can be
 * read back and disagreed with. A router whose output is a model name is a router nobody can
 * audit.
 *
 * @param tier which class of model the rules landed on.
 * @param model the model itself, with the prices its cost was computed from.
 * @param reason one sentence naming the rule that decided it and the number it compared.
 *     Deterministic: the same complexity always produces the same sentence.
 */
public record RoutingDecision(ModelTier tier, ModelSpec model, String reason) {

    public RoutingDecision {
        Objects.requireNonNull(tier, "tier");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(reason, "reason");
        if (reason.isBlank()) {
            throw new IllegalArgumentException("a routing decision without a reason is not auditable");
        }
    }
}
