package dev.tape.engine.narrative;

import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.Evidence;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * How much explaining an alert needs, measured before any model is chosen.
 *
 * <p>Three numbers, all read off the alert and its neighbours. Deliberately not a score: a score
 * would need weights nobody could justify, and the routing rules it fed would be impossible to
 * argue with after the fact. These are the raw quantities, and {@link ModelRouter} applies named
 * rules to them.
 *
 * <p><b>Symbol count is not one of the numbers.</b> The brief lists "single-symbol" as a condition
 * for the cheap tier, and it is structurally always true here: an {@link Alert} is produced by one
 * detector pipeline over one session, and a session is one symbol on one date. Carrying a field
 * that can never be anything but 1 would be a routing input nobody could ever exercise, so the
 * condition is recorded here as satisfied by construction rather than as dead arithmetic. If
 * cross-symbol alerts ever exist, this is the record that grows a component.
 *
 * @param implicatedOrders how many distinct orders or messages the evidence names. Zero for a rule
 *     that makes a claim about aggregate flow rather than about specific orders.
 * @param spanNanos how long the implicated activity ran, in session nanoseconds.
 * @param detectors how many distinct rules fired over an overlapping stretch of the session,
 *     including this one. One means an isolated finding; more means the reviewer is looking at
 *     several rules describing the same moment, which is the harder thing to write about.
 */
public record AlertComplexity(int implicatedOrders, long spanNanos, int detectors) {

    public AlertComplexity {
        if (implicatedOrders < 0) {
            throw new IllegalArgumentException("implicatedOrders must not be negative, got: " + implicatedOrders);
        }
        if (spanNanos < 0) {
            throw new IllegalArgumentException("spanNanos must not be negative, got: " + spanNanos);
        }
        if (detectors < 1) {
            throw new IllegalArgumentException("detectors counts the alert itself, so it is at least 1");
        }
    }

    /**
     * Measures one alert against the session it came from.
     *
     * <p>Pure and order-independent: {@code sessionAlerts} is read, never held, and the result
     * depends only on which alerts overlap, not on the order they arrive in.
     *
     * @param alert the alert being measured. Need not appear in {@code sessionAlerts}; it counts
     *     itself regardless.
     * @param sessionAlerts every alert for the session, for the overlap test.
     * @param overlapWindowNanos how far either side of this alert's span another alert may sit and
     *     still count as describing the same moment.
     */
    public static AlertComplexity measure(Alert alert, List<Alert> sessionAlerts, long overlapWindowNanos) {
        Objects.requireNonNull(alert, "alert");
        Objects.requireNonNull(sessionAlerts, "sessionAlerts");
        if (overlapWindowNanos < 0) {
            throw new IllegalArgumentException("overlapWindowNanos must not be negative");
        }

        long from = alert.timestampStartNanos() - overlapWindowNanos;
        long to = alert.timestampEndNanos() + overlapWindowNanos;

        Set<DetectorType> overlapping = EnumSet.of(alert.type());
        for (Alert other : sessionAlerts) {
            if (other.timestampStartNanos() <= to && other.timestampEndNanos() >= from) {
                overlapping.add(other.type());
            }
        }
        return new AlertComplexity(implicatedOrders(alert.evidence()), alert.durationNanos(), overlapping.size());
    }

    /**
     * How many orders or order messages a payload names.
     *
     * <p>Switching on the sealed interface rather than reflecting over it, so a sixth detector
     * fails to compile here instead of being silently counted as zero and routed to the cheap
     * model forever.
     */
    private static int implicatedOrders(Evidence evidence) {
        return switch (evidence) {
            case Evidence.Layering layering -> layering.orders().size();
            // One order placed and pulled. The rule is about a single order by construction.
            case Evidence.Spoofing ignored -> 1;
            // Message count, not order count: a stuffing burst is places and cancels at one
            // price, and the message is the unit the rule counts and the reviewer reads.
            case Evidence.QuoteStuffing stuffing -> stuffing.messages();
            case Evidence.MomentumIgnition ignition -> ignition.burstTrades();
            // Names no orders at all -- the claim is about aggregate flow over five minutes.
            // Its span is what makes it hard to explain, and the span rule is what catches it.
            case Evidence.MarkingTheClose ignored -> 0;
        };
    }
}
