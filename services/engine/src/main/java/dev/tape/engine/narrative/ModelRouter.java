package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * Picks the model for an alert.
 *
 * <p>Three named rules over {@link AlertComplexity}, evaluated in a fixed order, each of which can
 * only escalate. Nothing here is learned, weighted or scored: the decision is arithmetic on
 * thresholds that live in {@link NarrativeConfig.Routing}, so it is reproducible, and its
 * {@link RoutingDecision#reason()} names the rule and the number that tripped it.
 *
 * <p>The rules, in order:
 *
 * <ol>
 *   <li><b>Multi-detector overlap.</b> More than one rule describing the same stretch of the
 *       session. This is first because it is the case where a cheap model most reliably writes
 *       something fluent and wrong -- it has to hold two rules' evidence at once and keep straight
 *       which order belongs to which.
 *   <li><b>Long span.</b> Implicated activity running at least {@code complexMinSpanNanos}. A
 *       thirty-second story has intermediate state; a two-hundred-millisecond one does not.
 *   <li><b>Size.</b> More than {@code complexMinImplicatedOrders} orders named in the evidence.
 * </ol>
 *
 * <p>Anything that trips none of them is {@link ModelTier#SIMPLE}, including the band between
 * {@code simpleMaxImplicatedOrders} and {@code complexMinImplicatedOrders} -- see
 * {@link NarrativeConfig.Routing} for why that gap resolves downward rather than upward.
 *
 * <p>Single-symbol, the brief's fourth condition, is satisfied by construction: an alert comes from
 * one session and a session is one symbol. {@link AlertComplexity} records why it is not a field.
 *
 * <p>Stateless and thread-safe.
 */
public final class ModelRouter {

    private final NarrativeConfig.Routing routing;
    private final NarrativeConfig.Models models;

    public ModelRouter(NarrativeConfig config) {
        Objects.requireNonNull(config, "config");
        this.routing = config.routing();
        this.models = config.models();
    }

    public RoutingDecision route(AlertComplexity complexity) {
        Objects.requireNonNull(complexity, "complexity");

        if (complexity.detectors() > 1) {
            return complex(complexity.detectors() + " detectors overlap this alert; a single-rule model would have "
                    + "to keep two sets of evidence straight");
        }
        if (complexity.spanNanos() >= routing.complexMinSpanNanos()) {
            return complex("the implicated activity spans " + millis(complexity.spanNanos()) + " ms, at or above the "
                    + millis(routing.complexMinSpanNanos()) + " ms long-span threshold");
        }
        if (complexity.implicatedOrders() > routing.complexMinImplicatedOrders()) {
            return complex("the evidence names " + complexity.implicatedOrders() + " orders, above the "
                    + routing.complexMinImplicatedOrders() + " large-cast threshold");
        }
        if (complexity.implicatedOrders() < routing.simpleMaxImplicatedOrders()) {
            return simple("one detector, " + millis(complexity.spanNanos()) + " ms, " + complexity.implicatedOrders()
                    + " orders named -- under every escalation threshold");
        }
        // The documented gap: at or above the simple ceiling, at or below the complex floor, with
        // no other signal. Still one rule on one symbol over a short span, so still cheap.
        return simple("one detector, " + millis(complexity.spanNanos()) + " ms, " + complexity.implicatedOrders()
                + " orders named -- between the " + routing.simpleMaxImplicatedOrders() + " and "
                + routing.complexMinImplicatedOrders() + " order thresholds, which resolves simple");
    }

    private RoutingDecision simple(String reason) {
        return new RoutingDecision(ModelTier.SIMPLE, models.forTier(ModelTier.SIMPLE), reason);
    }

    private RoutingDecision complex(String reason) {
        return new RoutingDecision(ModelTier.COMPLEX, models.forTier(ModelTier.COMPLEX), reason);
    }

    /** Nanoseconds as whole milliseconds. Reasons are read by people, and people do not read nanos. */
    private static long millis(long nanos) {
        return nanos / 1_000_000L;
    }
}
