package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;

/**
 * Disproportionate, one-sided aggression in the closing minutes.
 *
 * <p>See {@code docs/detectors/marking-the-close.md} -- and in particular its false-positive
 * section, because this is by some distance the least specific of the five. Every legitimate reason
 * to trade at the close produces elevated one-sided volume in exactly this window.
 *
 * <p>Both halves are required. Absolute volume is useless as a test: closing volume is structurally
 * enormous on every stock, every day. The rule is that the closing window's <em>rate</em> is a
 * multiple of the session's own rate, and that the flow is one-sided.
 *
 * <h2>The baseline is the session's own</h2>
 *
 * <p>Aggressive shares per minute over the session excluding the closing window. Self-normalising,
 * so no reference data is needed and a quiet name is compared against its own quiet. The exclusion
 * matters: including the window in its own baseline would drag the baseline up by precisely the
 * amount being tested.
 *
 * <h2>Bounds</h2>
 *
 * <p>Volume is accumulated into fixed-width buckets rather than by keeping prints -- three
 * {@code long[]} of one bucket per second of a day, about two megabytes, allocated once and never
 * grown. Keeping every execution would be bounded by the session too, but by a much larger number
 * and for no gain: the rule only ever asks for sums over ranges.
 */
public final class MarkingTheCloseDetector implements Detector {

    private static final long NANOS_PER_MINUTE = 60L * 1_000_000_000L;
    private static final long NANOS_PER_DAY = 24L * 60L * 60L * 1_000_000_000L;

    private final SurveillanceConfig.MarkingTheClose config;
    private final int bucketCount;

    private long[] buyShares;
    private long[] sellShares;

    /** First seq seen in each bucket, so an alert can name where its window began. */
    private long[] firstSeq;

    private long firstTimestampNanos = -1L;
    private long totalBuyShares;
    private long totalSellShares;

    public MarkingTheCloseDetector(SurveillanceConfig.MarkingTheClose config) {
        this.config = config;
        this.bucketCount = (int) (NANOS_PER_DAY / config.bucketNanos());
    }

    @Override
    public DetectorType type() {
        return DetectorType.MARKING_THE_CLOSE;
    }

    @Override
    public void observe(MarketEvent event, AlertSink sink) {
        if (!event.isExecution()) {
            return;
        }
        if (buyShares == null) {
            buyShares = new long[bucketCount];
            sellShares = new long[bucketCount];
            firstSeq = new long[bucketCount];
        }
        if (firstTimestampNanos < 0) {
            firstTimestampNanos = event.timestampNanos();
        }
        int bucket = bucketOf(event.timestampNanos());
        if (bucket < 0 || bucket >= bucketCount) {
            // A timestamp outside the day is data corruption rather than a quiet edge case, but
            // this rule is not the place to fail the session; the reader validates timestamps.
            return;
        }
        if (firstSeq[bucket] == 0L) {
            firstSeq[bucket] = event.seq();
        }
        int shares = event.message().shares();
        if (event.aggressorSide() == Side.BUY) {
            buyShares[bucket] += shares;
            totalBuyShares += shares;
        } else {
            sellShares[bucket] += shares;
            totalSellShares += shares;
        }
    }

    @Override
    public void sessionEnded(long lastSeq, long lastTimestampNanos, AlertSink sink) {
        if (buyShares == null || firstTimestampNanos < 0) {
            return;
        }
        // The close is where the data stops, not a hardcoded 16:00: a session is whatever was
        // ingested, and a truncated file has no close to mark.
        long windowStartNanos = lastTimestampNanos - config.closingWindowNanos();
        if (windowStartNanos <= firstTimestampNanos) {
            return;
        }
        long baselineNanos = windowStartNanos - firstTimestampNanos;
        if (baselineNanos < config.minBaselineNanos()) {
            return;
        }

        int fromBucket = Math.max(0, bucketOf(windowStartNanos) + 1);
        int toBucket = Math.min(bucketCount - 1, bucketOf(lastTimestampNanos));
        long closingBuy = 0;
        long closingSell = 0;
        long windowStartSeq = 0;
        for (int bucket = fromBucket; bucket <= toBucket; bucket++) {
            closingBuy += buyShares[bucket];
            closingSell += sellShares[bucket];
            if (windowStartSeq == 0L && firstSeq[bucket] != 0L) {
                windowStartSeq = firstSeq[bucket];
            }
        }
        long closingShares = closingBuy + closingSell;
        if (closingShares < config.minClosingShares() || windowStartSeq == 0L) {
            return;
        }

        long baselineShares = totalBuyShares + totalSellShares - closingShares;
        long baselineRate = perMinute(baselineShares, baselineNanos);
        if (baselineRate <= 0) {
            // No meaningful session to compare against; a multiple off zero is not a finding.
            return;
        }
        long closingRate = perMinute(closingShares, config.closingWindowNanos());
        double multiple = (double) closingRate / baselineRate;
        if (multiple < config.volumeMultiple()) {
            return;
        }
        double imbalance = (double) Math.abs(closingBuy - closingSell) / closingShares;
        if (imbalance < config.minImbalance()) {
            return;
        }

        Side dominant = closingBuy >= closingSell ? Side.BUY : Side.SELL;
        Evidence evidence = new Evidence.MarkingTheClose(
                dominant,
                closingBuy,
                closingSell,
                closingRate,
                baselineRate,
                multiple,
                imbalance,
                config.closingWindowNanos());
        String summary = String.format(
                "closing %d minutes ran %.1fx the session rate, %.0f%% %s-side",
                config.closingWindowNanos() / NANOS_PER_MINUTE,
                multiple,
                imbalance * 100,
                dominant == Side.BUY ? "buy" : "sell");
        sink.accept(new Alert(
                DetectorType.MARKING_THE_CLOSE,
                severity(multiple),
                windowStartSeq,
                lastSeq,
                windowStartNanos,
                lastTimestampNanos,
                summary,
                evidence));
    }

    /** Double the required multiple is a close nobody would explain as ordinary rebalancing. */
    private AlertSeverity severity(double multiple) {
        return multiple >= 2 * config.volumeMultiple() ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
    }

    private static long perMinute(long shares, long spanNanos) {
        return spanNanos <= 0 ? 0L : Math.round((double) shares * NANOS_PER_MINUTE / spanNanos);
    }

    private int bucketOf(long timestampNanos) {
        return (int) (timestampNanos / config.bucketNanos());
    }

    @Override
    public void reset() {
        buyShares = null;
        sellShares = null;
        firstSeq = null;
        firstTimestampNanos = -1L;
        totalBuyShares = 0;
        totalSellShares = 0;
    }
}
