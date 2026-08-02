package dev.tape.engine.surveillance;

import java.util.Objects;

/**
 * Every number the detectors compare against.
 *
 * <p>One class, so a threshold can be found, changed and reviewed in one place, and so that no
 * detector body contains a numeric literal. A magic number inside a rule is a threshold nobody can
 * tune and nobody can audit -- and these thresholds are the difference between a useful review
 * queue and four thousand alerts a day.
 *
 * <p>The reasoning behind each default is in {@code docs/detectors/<name>.md}, alongside the
 * false-positive modes the value trades against. The defaults were chosen from market structure
 * first and then checked against the AAPL 2012-06-21 sample; where a value moved after that check,
 * the doc records what it was and what the count did.
 *
 * <p>Bounds live here too. They are not thresholds -- they do not decide whether a rule fires --
 * but they are the answer to "how much can this remember", and a detector with an unbounded memory
 * is a leak with a six-and-a-half hour fuse.
 *
 * <p>Durations are nanoseconds because that is the unit the data arrives in; converting at the edge
 * and comparing in the same unit everywhere removes a whole class of factor-of-1000 bug.
 */
public record SurveillanceConfig(
        Layering layering,
        Spoofing spoofing,
        QuoteStuffing quoteStuffing,
        MomentumIgnition momentumIgnition,
        MarkingTheClose markingTheClose) {

    private static final long MILLIS = 1_000_000L;
    private static final long SECONDS = 1_000L * MILLIS;
    private static final long MINUTES = 60L * SECONDS;

    public SurveillanceConfig {
        Objects.requireNonNull(layering, "layering");
        Objects.requireNonNull(spoofing, "spoofing");
        Objects.requireNonNull(quoteStuffing, "quoteStuffing");
        Objects.requireNonNull(momentumIgnition, "momentumIgnition");
        Objects.requireNonNull(markingTheClose, "markingTheClose");
    }

    /** See {@code docs/detectors/layering.md}. */
    public record Layering(
            int minOrders,
            long minStackShares,
            long placementWindowNanos,
            long tradeWindowNanos,
            long cancelWindowNanos,
            double minCancelledFraction,
            int minTradeShares,
            int maxTrackedOrdersPerSide,
            int maxPendingCandidates) {

        public Layering {
            requirePositive(minOrders, "minOrders");
            requirePositive(minStackShares, "minStackShares");
            requirePositive(placementWindowNanos, "placementWindowNanos");
            requirePositive(tradeWindowNanos, "tradeWindowNanos");
            requirePositive(cancelWindowNanos, "cancelWindowNanos");
            requireFraction(minCancelledFraction, "minCancelledFraction");
            requirePositive(minTradeShares, "minTradeShares");
            requirePositive(maxTrackedOrdersPerSide, "maxTrackedOrdersPerSide");
            requirePositive(maxPendingCandidates, "maxPendingCandidates");
        }

        public static Layering defaults() {
            return new Layering(4, 300L, 2 * SECONDS, 3 * SECONDS, 3 * SECONDS, 0.75, 100, 512, 32);
        }
    }

    /** See {@code docs/detectors/spoofing.md}. */
    public record Spoofing(
            int minShares,
            double sizeMultipleOfLevel,
            long nearTouchTicks,
            long maxLifetimeNanos,
            long minMidMoveHalfTicks,
            long replacementWindowNanos,
            double replacementSharesFraction,
            long replacementTicks,
            int maxTrackedOrders,
            int maxPendingAlerts) {

        public Spoofing {
            requirePositive(minShares, "minShares");
            requirePositive(sizeMultipleOfLevel, "sizeMultipleOfLevel");
            requirePositive(nearTouchTicks, "nearTouchTicks");
            requirePositive(maxLifetimeNanos, "maxLifetimeNanos");
            requirePositive(minMidMoveHalfTicks, "minMidMoveHalfTicks");
            requirePositive(replacementWindowNanos, "replacementWindowNanos");
            requireFraction(replacementSharesFraction, "replacementSharesFraction");
            requirePositive(replacementTicks, "replacementTicks");
            requirePositive(maxTrackedOrders, "maxTrackedOrders");
            requirePositive(maxPendingAlerts, "maxPendingAlerts");
        }

        public static Spoofing defaults() {
            return new Spoofing(500, 3.0, 500, 500 * MILLIS, 100, 1 * SECONDS, 0.5, 500, 4096, 256);
        }
    }

    /** See {@code docs/detectors/quote-stuffing.md}. The proxy is a price level, not a participant. */
    public record QuoteStuffing(
            long windowNanos,
            int minMessages,
            double maxFillRatio,
            int minCancels,
            long cooldownNanos,
            int maxTrackedLevels,
            int maxWindowMessages) {

        public QuoteStuffing {
            requirePositive(windowNanos, "windowNanos");
            requirePositive(minMessages, "minMessages");
            requireFraction(maxFillRatio, "maxFillRatio");
            requirePositive(minCancels, "minCancels");
            requirePositive(cooldownNanos, "cooldownNanos");
            requirePositive(maxTrackedLevels, "maxTrackedLevels");
            if (maxWindowMessages < minMessages) {
                throw new IllegalArgumentException(
                        "maxWindowMessages " + maxWindowMessages + " cannot be below minMessages " + minMessages);
            }
        }

        public static QuoteStuffing defaults() {
            return new QuoteStuffing(100 * MILLIS, 50, 0.02, 20, 1 * SECONDS, 256, 1024);
        }
    }

    /** See {@code docs/detectors/momentum-ignition.md}. */
    public record MomentumIgnition(
            long burstWindowNanos,
            int minBurstTrades,
            long minBurstShares,
            long minMoveHalfTicks,
            long reversalWindowNanos,
            double minReversalFraction,
            int maxTrackedTrades) {

        public MomentumIgnition {
            requirePositive(burstWindowNanos, "burstWindowNanos");
            requirePositive(minBurstTrades, "minBurstTrades");
            requirePositive(minBurstShares, "minBurstShares");
            requirePositive(minMoveHalfTicks, "minMoveHalfTicks");
            requirePositive(reversalWindowNanos, "reversalWindowNanos");
            requirePositive(minReversalFraction, "minReversalFraction");
            requirePositive(maxTrackedTrades, "maxTrackedTrades");
        }

        public static MomentumIgnition defaults() {
            return new MomentumIgnition(2 * SECONDS, 5, 2_000L, 400, 30 * SECONDS, 0.5, 4096);
        }
    }

    /** See {@code docs/detectors/marking-the-close.md}. */
    public record MarkingTheClose(
            long closingWindowNanos,
            double volumeMultiple,
            double minImbalance,
            long minBaselineNanos,
            long minClosingShares,
            long bucketNanos) {

        public MarkingTheClose {
            requirePositive(closingWindowNanos, "closingWindowNanos");
            requirePositive(volumeMultiple, "volumeMultiple");
            requireFraction(minImbalance, "minImbalance");
            requirePositive(minBaselineNanos, "minBaselineNanos");
            requirePositive(minClosingShares, "minClosingShares");
            requirePositive(bucketNanos, "bucketNanos");
            if (closingWindowNanos % bucketNanos != 0) {
                throw new IllegalArgumentException("closingWindowNanos must be a whole number of buckets");
            }
        }

        public static MarkingTheClose defaults() {
            // One-second buckets: a 6.5-hour session is 23,400 of them, which is a bounded and
            // exact way to hold a whole day's volume profile without keeping every print.
            return new MarkingTheClose(5 * MINUTES, 4.0, 0.35, 30 * MINUTES, 5_000L, 1 * SECONDS);
        }
    }

    /** The documented defaults, as shipped in {@code application.yml}. */
    public static SurveillanceConfig defaults() {
        return new SurveillanceConfig(
                Layering.defaults(),
                Spoofing.defaults(),
                QuoteStuffing.defaults(),
                MomentumIgnition.defaults(),
                MarkingTheClose.defaults());
    }

    private static void requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got: " + value);
        }
    }

    private static void requirePositive(double value, String name) {
        if (!(value > 0)) {
            throw new IllegalArgumentException(name + " must be positive, got: " + value);
        }
    }

    private static void requireFraction(double value, String name) {
        if (!(value >= 0) || !(value <= 1)) {
            throw new IllegalArgumentException(name + " must be between 0 and 1, got: " + value);
        }
    }
}
