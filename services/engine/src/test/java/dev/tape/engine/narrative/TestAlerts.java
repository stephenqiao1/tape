package dev.tape.engine.narrative;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.Evidence;
import java.util.ArrayList;
import java.util.List;

/**
 * Alerts to route and explain, shaped like the ones the detectors actually produce.
 *
 * <p>The numbers are taken from {@code docs/detectors/calibration.md} -- the layering ladder at
 * seq 93244 and the spoof at seq 78434 are the two alerts a human read out of the sample day and
 * confirmed by eye. Using them here means the routing and prompt tests are exercised against
 * shapes that exist rather than shapes that were convenient.
 */
final class TestAlerts {

    /** 09:30 in nanoseconds after midnight, so timestamps look like session timestamps. */
    static final long OPEN_NANOS = 34_200_000_000_000L;

    private TestAlerts() {}

    /** The confirmed layering ladder: four bids, a 180-share opposite-side print, three withdrawn. */
    static Alert layering(int orders, long startNanos, long spanNanos) {
        List<Evidence.LayeredOrder> stack = new ArrayList<>(orders);
        for (int i = 0; i < orders; i++) {
            stack.add(new Evidence.LayeredOrder(93_000L + i, 5_857_900L - i * 300L, 100, 93_244L + i, 93_301L + i));
        }
        return new Alert(
                DetectorType.LAYERING,
                AlertSeverity.WARNING,
                93_244L,
                93_309L,
                startNanos,
                startNanos + spanNanos,
                orders + " bid orders at worsening prices, 3 withdrawn after an opposite-side trade",
                new Evidence.Layering(Side.BUY, stack, 93_280L, 5_858_000L, 180, 3, 0.75, 300_000_000L));
    }

    /** The confirmed spoof: 1,200 shares a cent off the ask touch, pulled after 185 ms. */
    static Alert spoofing(long startNanos, long spanNanos) {
        return new Alert(
                DetectorType.SPOOFING,
                AlertSeverity.CRITICAL,
                78_434L,
                78_442L,
                startNanos,
                startNanos + spanNanos,
                "1200 shares pulled after 185 ms with the mid 4 cents in its favour",
                new Evidence.Spoofing(
                        77L,
                        Side.SELL,
                        5_860_000L,
                        1_200,
                        400L,
                        3.0,
                        100L,
                        185_000_000L,
                        11_710_000L,
                        11_710_400L,
                        400L));
    }

    /** A stuffing burst: 50 messages at one price, zero fills. Names 50 "orders" by message count. */
    static Alert quoteStuffing(int messages, long startNanos, long spanNanos) {
        return new Alert(
                DetectorType.QUOTE_STUFFING,
                AlertSeverity.WARNING,
                3_833L,
                3_883L,
                startNanos,
                startNanos + spanNanos,
                messages + " messages at 585.27 with no executions",
                new Evidence.QuoteStuffing(Side.BUY, 5_852_700L, messages, messages / 2, 0, 0.0, spanNanos));
    }

    /** Marking the close: names no orders at all, and spans five minutes. */
    static Alert markingTheClose(long startNanos, long spanNanos) {
        return new Alert(
                DetectorType.MARKING_THE_CLOSE,
                AlertSeverity.CRITICAL,
                400_000L,
                400_390L,
                startNanos,
                startNanos + spanNanos,
                "closing volume 4.97x baseline, 41% sell-side imbalance",
                new Evidence.MarkingTheClose(Side.BUY, 69_841L, 102_824L, 34_533L, 6_955L, 4.97, 0.41, spanNanos));
    }
}
