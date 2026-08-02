package dev.tape.engine.surveillance;

import dev.tape.engine.model.Side;
import java.util.List;
import java.util.Objects;

/**
 * What a detector saw, in enough detail to argue with.
 *
 * <p>Every number a threshold was compared against appears here, alongside the specific orders and
 * prices involved. That is the difference between an alert somebody can review and an alert
 * somebody has to trust: a reviewer can recompute the rule from the payload and disagree with it.
 *
 * <p>Sealed, so adding a sixth detector forces the serialiser to be updated rather than silently
 * writing an empty payload. Each variant is a plain record and is written to
 * {@code market.alerts.payload} as jsonb with the component names as keys -- the shape of the
 * record is the shape of the payload, and it is queryable in SQL without being parsed.
 *
 * <p>Prices are ticks and sizes are shares, per {@code AGENTS.md} §4; nothing here is a float
 * except the derived ratios, which are ratios rather than money.
 */
public sealed interface Evidence {

    /**
     * One order in a layered stack.
     *
     * @param orderId the venue reference number.
     * @param priceTicks where it was placed.
     * @param shares how big it was.
     * @param placedSeq the message that placed it.
     * @param cancelledSeq the message that cancelled it, or {@code -1} if it was still resting when
     *     the alert fired. Not null-able because the payload is read by SQL, where a sentinel is
     *     easier to filter on than a missing key.
     */
    record LayeredOrder(long orderId, long priceTicks, int shares, long placedSeq, long cancelledSeq) {}

    /**
     * @param side the side the stack was built on.
     * @param orders the stack, in placement order, prices moving away from the touch.
     * @param tradeSeq the opposite-side aggression that the stack preceded.
     * @param tradePriceTicks where that trade happened.
     * @param tradeShares how big it was.
     * @param cancelledOrders how many of the stack were withdrawn.
     * @param cancelledFraction that count over the stack size -- the number compared against the
     *     threshold.
     * @param placementSpanNanos first to last placement, so a reviewer can see how fast it went up.
     */
    record Layering(
            Side side,
            List<LayeredOrder> orders,
            long tradeSeq,
            long tradePriceTicks,
            int tradeShares,
            int cancelledOrders,
            double cancelledFraction,
            long placementSpanNanos)
            implements Evidence {

        public Layering {
            orders = List.copyOf(orders);
            Objects.requireNonNull(side, "side");
        }
    }

    /**
     * @param orderId the order that was placed and pulled.
     * @param side which side it sat on.
     * @param priceTicks where it was placed.
     * @param shares how big it was.
     * @param levelSharesBefore what was already displayed at that price -- the denominator of the
     *     size multiple, and the reason "large" is relative rather than absolute.
     * @param sizeMultiple {@code shares / levelSharesBefore}, or the configured multiple's ceiling
     *     when the level was empty.
     * @param distanceFromTouchTicks how far inside the book it sat when placed.
     * @param lifetimeNanos placement to cancellation.
     * @param midBeforeHalfTicks mid at placement, in half-ticks ({@code bestBid + bestAsk},
     *     undivided, so no rounding is introduced).
     * @param midAfterHalfTicks mid at cancellation, same units.
     * @param midMoveHalfTicks the favourable movement -- positive means it moved the way the order
     *     would have wanted.
     */
    record Spoofing(
            long orderId,
            Side side,
            long priceTicks,
            int shares,
            long levelSharesBefore,
            double sizeMultiple,
            long distanceFromTouchTicks,
            long lifetimeNanos,
            long midBeforeHalfTicks,
            long midAfterHalfTicks,
            long midMoveHalfTicks)
            implements Evidence {

        public Spoofing {
            Objects.requireNonNull(side, "side");
        }
    }

    /**
     * @param side the side of the level that was hammered.
     * @param priceTicks the level. <b>This is the grouping proxy, not a participant</b> -- see
     *     {@code docs/detectors/quote-stuffing.md}. LOBSTER has no participant identity.
     * @param messages order messages inside the window.
     * @param cancels how many of them withdrew liquidity.
     * @param executions how many traded.
     * @param fillRatio {@code executions / messages} -- the "near-zero" the rule is named for.
     * @param windowNanos the rolling window the counts were taken over.
     */
    record QuoteStuffing(
            Side side, long priceTicks, int messages, int cancels, int executions, double fillRatio, long windowNanos)
            implements Evidence {

        public QuoteStuffing {
            Objects.requireNonNull(side, "side");
        }
    }

    /**
     * @param burstSide the aggressor side of the ignition.
     * @param burstTrades how many aggressive prints made it up.
     * @param burstShares their total size.
     * @param burstSpanNanos how long the burst took.
     * @param midMoveHalfTicks how far the mid was displaced, in the burst's direction.
     * @param reversalShares opposite-side aggression that followed.
     * @param reversalFraction {@code reversalShares / burstShares} -- how much of the position came
     *     straight back off.
     * @param reversalDelayNanos from the end of the burst to the end of the reversal.
     */
    record MomentumIgnition(
            Side burstSide,
            int burstTrades,
            long burstShares,
            long burstSpanNanos,
            long midMoveHalfTicks,
            long reversalShares,
            double reversalFraction,
            long reversalDelayNanos)
            implements Evidence {

        public MomentumIgnition {
            Objects.requireNonNull(burstSide, "burstSide");
        }
    }

    /**
     * @param dominantSide which way the closing flow leaned.
     * @param closingBuyShares aggressive buying inside the window.
     * @param closingSellShares aggressive selling inside the window.
     * @param closingSharesPerMinute the window's rate.
     * @param baselineSharesPerMinute the same rate over the rest of the session, which is what
     *     makes the test self-normalising rather than dependent on reference data.
     * @param volumeMultiple closing rate over baseline rate.
     * @param imbalance {@code |buy - sell| / (buy + sell)} inside the window.
     * @param windowNanos how much of the end of the session was examined.
     */
    record MarkingTheClose(
            Side dominantSide,
            long closingBuyShares,
            long closingSellShares,
            long closingSharesPerMinute,
            long baselineSharesPerMinute,
            double volumeMultiple,
            double imbalance,
            long windowNanos)
            implements Evidence {

        public MarkingTheClose {
            Objects.requireNonNull(dominantSide, "dominantSide");
        }
    }
}
