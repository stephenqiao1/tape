package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A large order placed at the touch, pulled in milliseconds, after the market moved toward it.
 *
 * <p>See {@code docs/detectors/spoofing.md}. Size, proximity, brevity and effect are all required:
 * fleeting orders are ordinary, and it is the price having moved the spoofer's way while the order
 * rested that separates a spoof from a quote somebody thought better of.
 *
 * <h2>Two places where the obvious measurement would be circular</h2>
 *
 * <p>The mid is taken from <em>before</em> the placement and from <em>before</em> the cancellation.
 * Taking it after the placement would include the spoof's own effect on the touch -- a large new
 * best bid moves the mid by itself, and the rule would be measuring its own input. Taking it after
 * the cancellation would include the mid snapping back as the order is removed. Both ends therefore
 * read the market as it stood with the order up but not counting the order's own arrival.
 *
 * <p>Size is measured against what was already displayed at that price rather than against an
 * absolute, so "large" means the same thing on a 200-share touch and a 20,000-share one.
 *
 * <h2>Cancel-replace is not spoofing</h2>
 *
 * <p>A trader walking a quote up as the market rises cancels and re-places continuously, and every
 * one of those cancellations is a large order pulled near the touch while the price moved toward
 * it. On the sample day this was the single largest source of alerts -- one 500-share bid stepping
 * 585.14, 585.15, 585.18, 585.19 produced four "spoofs" describing one ordinary reprice.
 *
 * <p>So an alert is held for {@code replacementWindowNanos} after the cancellation and dropped if a
 * comparable order reappears on the same side near the same price. Withdrawing interest and moving
 * it are different acts; only the first is what this rule is named for. The cost is that alerts
 * arrive up to one window late, which for a review queue is nothing.
 *
 * <h2>Bounds</h2>
 *
 * <p>Candidates are evicted as soon as they outlive {@code maxLifetimeNanos} -- an order that
 * rested longer than that cannot qualify however it ends -- and the map is additionally capped at
 * {@code maxTrackedOrders} with oldest-first eviction.
 */
public final class SpoofingDetector implements Detector {

    private final SurveillanceConfig.Spoofing config;

    /** Probed by key only, never iterated for output. */
    private final Map<Long, Candidate> candidates = new HashMap<>();

    /** Insertion order, for eviction and for the age sweep. */
    private final ArrayDeque<Candidate> byAge = new ArrayDeque<>();

    /** Alerts waiting to see whether the order they describe gets replaced. Oldest first. */
    private final List<Pending> pending = new ArrayList<>();

    public SpoofingDetector(SurveillanceConfig.Spoofing config) {
        this.config = config;
    }

    @Override
    public DetectorType type() {
        return DetectorType.SPOOFING;
    }

    @Override
    public void observe(MarketEvent event, AlertSink sink) {
        expire(event.timestampNanos());
        releaseUnreplaced(event.timestampNanos(), sink);

        switch (event.message().type()) {
            case NEW_LIMIT_ORDER -> {
                suppressIfReplacement(event);
                consider(event);
            }
            case DELETE -> resolve(event, sink);
            case PARTIAL_CANCEL, VISIBLE_EXECUTION ->
                // Partially cancelled or partially filled means the order was doing something
                // other than sitting there being looked at. Either way it stops being a candidate.
                drop(event.message().orderId());
            default -> {
                // Hidden executions carry order id 0 and touch no resting order; halts and cross
                // trades move nothing. None of them can resolve a candidate.
            }
        }
    }

    private void consider(MarketEvent event) {
        int shares = event.message().shares();
        if (shares < config.minShares()) {
            return;
        }
        Side side = event.message().side();
        Long touch = side == Side.BUY ? event.bestBidTicksBefore() : event.bestAskTicksBefore();
        Long midBefore = event.midBeforeHalfTicks();
        if (touch == null || midBefore == null) {
            // A one-sided book has no mid to measure an effect against.
            return;
        }
        long distance = Math.abs(event.message().priceTicks() - touch);
        if (distance > config.nearTouchTicks()) {
            return;
        }
        // What was displayed at this price before this order joined it. The delta reports the
        // level after the add, so the difference is what was already there.
        long levelSharesBefore = Math.max(0L, event.delta().newLevelShares() - shares);
        double multiple = (double) shares / Math.max(1L, levelSharesBefore);
        if (levelSharesBefore > 0 && multiple < config.sizeMultipleOfLevel()) {
            return;
        }

        Candidate candidate = new Candidate(
                event.message().orderId(),
                side,
                event.message().priceTicks(),
                shares,
                levelSharesBefore,
                multiple,
                distance,
                event.seq(),
                event.timestampNanos(),
                midBefore);
        Candidate displaced = candidates.put(candidate.orderId, candidate);
        if (displaced != null) {
            displaced.superseded = true;
        }
        byAge.addLast(candidate);
        while (byAge.size() > config.maxTrackedOrders()) {
            forget(byAge.removeFirst());
        }
    }

    private void resolve(MarketEvent event, AlertSink sink) {
        Candidate candidate = candidates.get(event.message().orderId());
        if (candidate == null) {
            return;
        }
        drop(candidate.orderId);

        long lifetime = event.timestampNanos() - candidate.placedTimestampNanos;
        if (lifetime > config.maxLifetimeNanos()) {
            return;
        }
        // The market as it stood with the order still up -- see the class note on circularity.
        Long midNow = event.midBeforeHalfTicks();
        if (midNow == null) {
            return;
        }
        long move = candidate.side == Side.BUY
                ? midNow - candidate.midAtPlacementHalfTicks
                : candidate.midAtPlacementHalfTicks - midNow;
        if (move < config.minMidMoveHalfTicks()) {
            return;
        }

        Evidence evidence = new Evidence.Spoofing(
                candidate.orderId,
                candidate.side,
                candidate.priceTicks,
                candidate.shares,
                candidate.levelSharesBefore,
                candidate.sizeMultiple,
                candidate.distanceFromTouchTicks,
                lifetime,
                candidate.midAtPlacementHalfTicks,
                midNow,
                move);
        String summary = String.format(
                "%d shares posted %d ticks from the %s touch, pulled after %d ms, mid moved %d half-ticks toward it",
                candidate.shares,
                candidate.distanceFromTouchTicks,
                candidate.side == Side.BUY ? "bid" : "ask",
                lifetime / 1_000_000L,
                move);
        Alert alert = new Alert(
                DetectorType.SPOOFING,
                severity(move),
                candidate.placedSeq,
                event.seq(),
                candidate.placedTimestampNanos,
                event.timestampNanos(),
                summary,
                evidence);
        pending.add(new Pending(alert, candidate.side, candidate.priceTicks, candidate.shares, event.timestampNanos()));
        while (pending.size() > config.maxPendingAlerts()) {
            // Over the cap the wait is abandoned rather than the alert: a finding held so long it
            // was forgotten is worse than one that might have been a reprice.
            sink.accept(pending.remove(0).alert());
        }
    }

    /** A comparable order back on the same side near the same price means the first was repriced. */
    private void suppressIfReplacement(MarketEvent event) {
        if (pending.isEmpty()) {
            return;
        }
        Side side = event.message().side();
        long priceTicks = event.message().priceTicks();
        int shares = event.message().shares();
        pending.removeIf(waiting -> waiting.side() == side
                && Math.abs(priceTicks - waiting.priceTicks()) <= config.replacementTicks()
                && shares >= waiting.shares() * config.replacementSharesFraction()
                && event.timestampNanos() - waiting.cancelledTimestampNanos() <= config.replacementWindowNanos());
    }

    /** Emits alerts whose replacement window has passed with nothing comparable coming back. */
    private void releaseUnreplaced(long now, AlertSink sink) {
        while (!pending.isEmpty() && now - pending.get(0).cancelledTimestampNanos() > config.replacementWindowNanos()) {
            sink.accept(pending.remove(0).alert());
        }
    }

    @Override
    public void sessionEnded(long lastSeq, long lastTimestampNanos, AlertSink sink) {
        // Anything still waiting at the close was never replaced.
        for (Pending waiting : pending) {
            sink.accept(waiting.alert());
        }
        pending.clear();
    }

    private record Pending(Alert alert, Side side, long priceTicks, int shares, long cancelledTimestampNanos) {}

    /** Twice the required displacement is a move nobody would call noise. */
    private AlertSeverity severity(long moveHalfTicks) {
        return moveHalfTicks >= 2 * config.minMidMoveHalfTicks() ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
    }

    private void drop(long orderId) {
        Candidate removed = candidates.remove(orderId);
        if (removed != null) {
            removed.superseded = true;
        }
    }

    private void expire(long now) {
        while (!byAge.isEmpty() && now - byAge.peekFirst().placedTimestampNanos > config.maxLifetimeNanos()) {
            forget(byAge.removeFirst());
        }
    }

    private void forget(Candidate candidate) {
        if (!candidate.superseded) {
            candidates.remove(candidate.orderId, candidate);
        }
    }

    @Override
    public void reset() {
        candidates.clear();
        byAge.clear();
        pending.clear();
    }

    private static final class Candidate {

        private final long orderId;
        private final Side side;
        private final long priceTicks;
        private final int shares;
        private final long levelSharesBefore;
        private final double sizeMultiple;
        private final long distanceFromTouchTicks;
        private final long placedSeq;
        private final long placedTimestampNanos;
        private final long midAtPlacementHalfTicks;

        /** True once this entry has left the id index, so the age sweep does not evict a newer one. */
        private boolean superseded;

        Candidate(
                long orderId,
                Side side,
                long priceTicks,
                int shares,
                long levelSharesBefore,
                double sizeMultiple,
                long distanceFromTouchTicks,
                long placedSeq,
                long placedTimestampNanos,
                long midAtPlacementHalfTicks) {
            this.orderId = orderId;
            this.side = side;
            this.priceTicks = priceTicks;
            this.shares = shares;
            this.levelSharesBefore = levelSharesBefore;
            this.sizeMultiple = sizeMultiple;
            this.distanceFromTouchTicks = distanceFromTouchTicks;
            this.placedSeq = placedSeq;
            this.placedTimestampNanos = placedTimestampNanos;
            this.midAtPlacementHalfTicks = midAtPlacementHalfTicks;
        }
    }
}
