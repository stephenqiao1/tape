package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stack, trade against what the stack implied, unstack.
 *
 * <p>See {@code docs/detectors/layering.md} for the market structure and the false-positive modes.
 * The rule in one sentence: at least {@code minOrders} new orders on one side at successively worse
 * prices inside a window, then an execution against that same side, then most of the stack
 * withdrawn.
 *
 * <p><b>The side arithmetic is the part that is easy to invert.</b> The layered orders sit on side
 * S; the trade that follows must be aggression from the <em>other</em> side. LOBSTER's direction
 * column names the <em>resting</em> order, so aggression against side S arrives as a message whose
 * own side <em>is</em> S. Reading that column as the aggressor would make this rule fire only on
 * the harmless mirror image of what it is looking for.
 *
 * <h2>Bounds</h2>
 *
 * <p>Placements are held per side, capped at {@code maxTrackedOrdersPerSide} and evicted oldest
 * first; anything older than the three windows combined can no longer contribute to an alert and
 * is dropped as messages arrive. Pending candidates -- stacks waiting to see whether they get
 * withdrawn -- are capped at {@code maxPendingCandidates}. An order-id map that grew all day would
 * be a leak with a six-and-a-half hour fuse.
 */
public final class LayeringDetector implements Detector {

    private final SurveillanceConfig.Layering config;

    /** Live placements per side, oldest first. Iterated in this order, never by hash. */
    private final ArrayDeque<Placement> bidPlacements = new ArrayDeque<>();

    private final ArrayDeque<Placement> askPlacements = new ArrayDeque<>();

    /** Probed by key only, never iterated, so its order cannot leak into an alert. */
    private final Map<Long, Placement> byOrderId = new HashMap<>();

    /** Stacks that have had their trade and are waiting to see whether they are withdrawn. */
    private final List<Candidate> pending = new ArrayList<>();

    private final long retentionNanos;

    public LayeringDetector(SurveillanceConfig.Layering config) {
        this.config = config;
        this.retentionNanos = config.placementWindowNanos() + config.tradeWindowNanos() + config.cancelWindowNanos();
    }

    @Override
    public DetectorType type() {
        return DetectorType.LAYERING;
    }

    @Override
    public void observe(MarketEvent event, AlertSink sink) {
        long now = event.timestampNanos();
        expire(now);

        if (event.isNewOrder()) {
            record(event);
            return;
        }
        if (event.isCancellation()) {
            noteCancellation(event, sink);
            return;
        }
        if (event.isExecution()) {
            noteExecution(event);
        }
    }

    private void record(MarketEvent event) {
        Side side = event.message().side();
        // The side is implied by which queue it goes in, so it is not repeated on the placement.
        Placement placement = new Placement(
                event.message().orderId(),
                event.message().priceTicks(),
                event.message().shares(),
                event.seq(),
                event.timestampNanos());
        ArrayDeque<Placement> queue = placements(side);
        queue.addLast(placement);
        // A duplicate id would mean the book core let two live orders share one, which it refuses.
        byOrderId.put(placement.orderId, placement);
        while (queue.size() > config.maxTrackedOrdersPerSide()) {
            forget(queue.removeFirst());
        }
    }

    private void noteExecution(MarketEvent event) {
        Placement hit = byOrderId.get(event.message().orderId());
        if (hit != null) {
            // A stack whose orders are trading is a stack that was providing liquidity, which is
            // the opposite of the claim. It stops being eligible.
            hit.traded = true;
        }
        if (event.message().shares() < config.minTradeShares()) {
            return;
        }
        if (pending.size() >= config.maxPendingCandidates()) {
            return;
        }
        // Aggression against side S arrives as a message on side S -- see the class note.
        Side stackedSide = event.message().side();
        List<Placement> stack = findStack(stackedSide, event.timestampNanos());
        if (stack == null) {
            return;
        }
        pending.add(new Candidate(
                stackedSide,
                stack,
                event.seq(),
                event.timestampNanos(),
                event.message().priceTicks(),
                event.message().shares()));
    }

    /**
     * The longest run of live placements at successively worse prices ending inside the placement
     * window, or null if there is no run long enough.
     *
     * <p>Monotonicity is what separates a deliberate ladder from ordinary quoting that happens to
     * touch several levels. "Worse" means further from the touch: descending for bids, ascending
     * for asks.
     */
    private List<Placement> findStack(Side side, long tradeTimestampNanos) {
        long earliest = tradeTimestampNanos - config.placementWindowNanos();
        List<Placement> run = new ArrayList<>();
        List<Placement> best = null;

        for (Placement placement : placements(side)) {
            if (placement.timestampNanos < earliest || placement.cancelled() || placement.traded) {
                run.clear();
                continue;
            }
            if (placement.timestampNanos > tradeTimestampNanos) {
                break;
            }
            Placement previous = run.isEmpty() ? null : run.get(run.size() - 1);
            if (previous != null && !isWorse(side, previous.priceTicks, placement.priceTicks)) {
                run.clear();
            }
            run.add(placement);
            if (run.size() >= config.minOrders() && (best == null || run.size() > best.size())) {
                best = new ArrayList<>(run);
            }
        }
        if (best == null) {
            return null;
        }
        // A ladder only deceives anyone if it is big enough to be read as depth. The sample day
        // is full of four-order ladders of eighteen shares apiece -- clearly one algorithm, and
        // clearly incapable of changing anybody's mind about where AAPL is bid.
        long stackShares = 0;
        for (Placement placement : best) {
            stackShares += placement.shares;
        }
        if (stackShares < config.minStackShares()) {
            return null;
        }
        // The trade has to follow the stack promptly; a ladder built and left alone for a minute
        // is not what the last order in it was for.
        Placement last = best.get(best.size() - 1);
        if (tradeTimestampNanos - last.timestampNanos > config.tradeWindowNanos()) {
            return null;
        }
        return best;
    }

    private static boolean isWorse(Side side, long previousPriceTicks, long priceTicks) {
        return side == Side.BUY ? priceTicks < previousPriceTicks : priceTicks > previousPriceTicks;
    }

    private void noteCancellation(MarketEvent event, AlertSink sink) {
        Placement placement = byOrderId.get(event.message().orderId());
        if (placement == null || placement.cancelled()) {
            return;
        }
        placement.cancelledSeq = event.seq();

        for (int i = 0; i < pending.size(); i++) {
            Candidate candidate = pending.get(i);
            if (event.timestampNanos() - candidate.tradeTimestampNanos > config.cancelWindowNanos()) {
                continue;
            }
            if (!candidate.orders.contains(placement)) {
                continue;
            }
            candidate.cancelled++;
            if (candidate.cancelledFraction() >= config.minCancelledFraction()) {
                sink.accept(candidate.toAlert(event.seq(), event.timestampNanos()));
                pending.remove(i);
                return;
            }
        }
    }

    private void expire(long now) {
        expire(bidPlacements, now);
        expire(askPlacements, now);
        pending.removeIf(candidate -> now - candidate.tradeTimestampNanos > config.cancelWindowNanos());
    }

    private void expire(ArrayDeque<Placement> queue, long now) {
        while (!queue.isEmpty() && now - queue.peekFirst().timestampNanos > retentionNanos) {
            forget(queue.removeFirst());
        }
    }

    private void forget(Placement placement) {
        // Only drop the index entry if it still points at this placement: an id reused after the
        // original was evicted would otherwise take the live one down with it.
        byOrderId.remove(placement.orderId, placement);
    }

    private ArrayDeque<Placement> placements(Side side) {
        return side == Side.BUY ? bidPlacements : askPlacements;
    }

    @Override
    public void reset() {
        bidPlacements.clear();
        askPlacements.clear();
        byOrderId.clear();
        pending.clear();
    }

    /** Mutable by design: a placement is amended when it is cancelled or traded. */
    private static final class Placement {

        private final long orderId;
        private final long priceTicks;
        private final int shares;
        private final long seq;
        private final long timestampNanos;

        private long cancelledSeq = -1L;
        private boolean traded;

        Placement(long orderId, long priceTicks, int shares, long seq, long timestampNanos) {
            this.orderId = orderId;
            this.priceTicks = priceTicks;
            this.shares = shares;
            this.seq = seq;
            this.timestampNanos = timestampNanos;
        }

        boolean cancelled() {
            return cancelledSeq >= 0;
        }
    }

    private final class Candidate {

        private final Side side;
        private final List<Placement> orders;
        private final long tradeSeq;
        private final long tradeTimestampNanos;
        private final long tradePriceTicks;
        private final int tradeShares;
        private int cancelled;

        Candidate(
                Side side,
                List<Placement> orders,
                long tradeSeq,
                long tradeTimestampNanos,
                long tradePriceTicks,
                int tradeShares) {
            this.side = side;
            this.orders = orders;
            this.tradeSeq = tradeSeq;
            this.tradeTimestampNanos = tradeTimestampNanos;
            this.tradePriceTicks = tradePriceTicks;
            this.tradeShares = tradeShares;
        }

        double cancelledFraction() {
            return (double) cancelled / orders.size();
        }

        Alert toAlert(long lastCancelSeq, long lastCancelTimestampNanos) {
            Placement first = orders.get(0);
            Placement last = orders.get(orders.size() - 1);
            List<Evidence.LayeredOrder> evidenceOrders = new ArrayList<>(orders.size());
            for (Placement placement : orders) {
                evidenceOrders.add(new Evidence.LayeredOrder(
                        placement.orderId,
                        placement.priceTicks,
                        placement.shares,
                        placement.seq,
                        placement.cancelledSeq));
            }
            double fraction = cancelledFraction();
            Evidence evidence = new Evidence.Layering(
                    side,
                    evidenceOrders,
                    tradeSeq,
                    tradePriceTicks,
                    tradeShares,
                    cancelled,
                    fraction,
                    last.timestampNanos - first.timestampNanos);
            String summary = String.format(
                    "%d %s orders at worsening prices, %d shares traded against them, %d of %d withdrawn",
                    orders.size(), side == Side.BUY ? "bid" : "ask", tradeShares, cancelled, orders.size());
            return new Alert(
                    DetectorType.LAYERING,
                    severity(fraction),
                    first.seq,
                    lastCancelSeq,
                    first.timestampNanos,
                    lastCancelTimestampNanos,
                    summary,
                    evidence);
        }

        /**
         * A stack twice the minimum size that was withdrawn in full is the strongest form of the
         * pattern; everything else that clears the thresholds is worth a look but not an alarm.
         */
        private AlertSeverity severity(double fraction) {
            return fraction >= 1.0 && orders.size() >= 2 * config.minOrders()
                    ? AlertSeverity.CRITICAL
                    : AlertSeverity.WARNING;
        }
    }
}
