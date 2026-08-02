package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import java.util.ArrayDeque;

/**
 * An aggressive burst that moves price, followed by the position coming straight back off.
 *
 * <p>See {@code docs/detectors/momentum-ignition.md}. The reversal is what makes this a rule rather
 * than a description of ordinary directional trading: markets move all the time, but somebody who
 * bought because they thought the price was going up does not sell it all back thirty seconds
 * later.
 *
 * <p>Everything here is defined by the <em>aggressor</em>, which {@link MarketEvent#aggressorSide()}
 * derives once. LOBSTER's direction column names the resting order, and reading it directly would
 * invert both halves of the rule.
 *
 * <h2>The reversal is measured net, not gross</h2>
 *
 * <p>A liquid name trades both ways continuously. Over any thirty-second window after any burst
 * there will be thousands of shares of opposite-side aggression, because that is what a market
 * does -- so counting gross opposite-side volume makes the reversal test almost free, and on the
 * sample day it fired 126 times, once every three minutes. Nothing that common is an allegation.
 *
 * <p>The test is therefore on the <em>net</em>: opposite-side aggression minus same-side aggression
 * in the window. That is the quantity that means "the position came back off" rather than "the
 * market kept trading". Ordinary churn nets to roughly zero and no longer qualifies.
 *
 * <h2>Bounds</h2>
 *
 * <p>One rolling deque of prints, capped at {@code maxTrackedTrades} and trimmed to the burst plus
 * reversal windows on every event. After an alert the window is cleared, so a single ignition
 * produces one alert rather than one per subsequent print while the pattern is still in scope.
 */
public final class MomentumIgnitionDetector implements Detector {

    private final SurveillanceConfig.MomentumIgnition config;

    /** Recent aggressive prints, oldest first. */
    private final ArrayDeque<Print> prints = new ArrayDeque<>();

    /** At most one burst is watched at a time; overlapping bursts describe the same event. */
    private Burst pending;

    private final long retentionNanos;

    public MomentumIgnitionDetector(SurveillanceConfig.MomentumIgnition config) {
        this.config = config;
        this.retentionNanos = config.burstWindowNanos() + config.reversalWindowNanos();
    }

    @Override
    public DetectorType type() {
        return DetectorType.MOMENTUM_IGNITION;
    }

    @Override
    public void observe(MarketEvent event, AlertSink sink) {
        long now = event.timestampNanos();
        trim(now);
        if (pending != null && now - pending.endTimestampNanos > config.reversalWindowNanos()) {
            pending = null;
        }
        if (!event.isExecution()) {
            return;
        }

        Print print = new Print(
                event.seq(),
                now,
                event.aggressorSide(),
                event.message().shares(),
                event.midBeforeHalfTicks(),
                event.midAfterHalfTicks());
        prints.addLast(print);
        while (prints.size() > config.maxTrackedTrades()) {
            prints.removeFirst();
        }

        if (pending != null) {
            watchForReversal(print, sink);
            return;
        }
        detectBurst(print);
    }

    /** A burst is only ever recognised on its own last print, so it is found once. */
    private void detectBurst(Print latest) {
        long earliest = latest.timestampNanos - config.burstWindowNanos();
        int trades = 0;
        long shares = 0;
        Print first = null;
        for (Print print : prints) {
            if (print.timestampNanos < earliest || print.aggressorSide != latest.aggressorSide) {
                continue;
            }
            if (first == null) {
                first = print;
            }
            trades++;
            shares += print.shares;
        }
        if (first == null || trades < config.minBurstTrades() || shares < config.minBurstShares()) {
            return;
        }
        // Mid before the first print of the burst against mid after the last: the displacement the
        // burst is responsible for, not including whatever the market did before it started.
        if (first.midBeforeHalfTicks == null || latest.midAfterHalfTicks == null) {
            return;
        }
        long move = latest.aggressorSide == Side.BUY
                ? latest.midAfterHalfTicks - first.midBeforeHalfTicks
                : first.midBeforeHalfTicks - latest.midAfterHalfTicks;
        if (move < config.minMoveHalfTicks()) {
            return;
        }
        pending = new Burst(
                latest.aggressorSide, trades, shares, first.seq, first.timestampNanos, latest.timestampNanos, move);
    }

    private void watchForReversal(Print print, AlertSink sink) {
        Burst burst = pending;
        if (print.timestampNanos <= burst.endTimestampNanos) {
            return;
        }
        if (print.aggressorSide == burst.side) {
            // Aggression in the burst's own direction is the opposite of an exit and is netted
            // off; without this, ordinary two-way flow satisfies the rule by itself.
            burst.continuationShares += print.shares;
            return;
        }
        burst.reversalShares += print.shares;
        long net = burst.reversalShares - burst.continuationShares;
        double fraction = (double) net / burst.shares;
        if (fraction < config.minReversalFraction()) {
            return;
        }

        Evidence evidence = new Evidence.MomentumIgnition(
                burst.side,
                burst.trades,
                burst.shares,
                burst.endTimestampNanos - burst.startTimestampNanos,
                burst.moveHalfTicks,
                net,
                fraction,
                print.timestampNanos - burst.endTimestampNanos);
        String summary = String.format(
                "%d aggressive %s prints moved the mid %d half-ticks, then %d shares came back the other way",
                burst.trades, burst.side == Side.BUY ? "buy" : "sell", burst.moveHalfTicks, net);
        sink.accept(new Alert(
                DetectorType.MOMENTUM_IGNITION,
                severity(fraction),
                burst.startSeq,
                print.seq,
                burst.startTimestampNanos,
                print.timestampNanos,
                summary,
                evidence));

        // One ignition, one alert: without clearing, every further print inside the reversal
        // window would re-fire on the same burst.
        pending = null;
        prints.clear();
    }

    /** A full round trip -- everything that went on came straight back off -- is the strong form. */
    private AlertSeverity severity(double reversalFraction) {
        return reversalFraction >= 1.0 ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
    }

    private void trim(long now) {
        while (!prints.isEmpty() && now - prints.peekFirst().timestampNanos > retentionNanos) {
            prints.removeFirst();
        }
    }

    @Override
    public void reset() {
        prints.clear();
        pending = null;
    }

    private record Print(
            long seq,
            long timestampNanos,
            Side aggressorSide,
            int shares,
            Long midBeforeHalfTicks,
            Long midAfterHalfTicks) {}

    /** Mutable: the reversal accumulates against it after the burst is fixed. */
    private static final class Burst {

        private final Side side;
        private final int trades;
        private final long shares;
        private final long startSeq;
        private final long startTimestampNanos;
        private final long endTimestampNanos;
        private final long moveHalfTicks;
        private long reversalShares;
        private long continuationShares;

        Burst(
                Side side,
                int trades,
                long shares,
                long startSeq,
                long startTimestampNanos,
                long endTimestampNanos,
                long moveHalfTicks) {
            this.side = side;
            this.trades = trades;
            this.shares = shares;
            this.startSeq = startSeq;
            this.startTimestampNanos = startTimestampNanos;
            this.endTimestampNanos = endTimestampNanos;
            this.moveHalfTicks = moveHalfTicks;
            // The burst's own last seq is not retained: an alert spans to the end of the
            // reversal, which has not happened yet.
        }
    }
}
