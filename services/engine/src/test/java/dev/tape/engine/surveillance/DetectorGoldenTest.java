package dev.tape.engine.surveillance;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.adapter.LobsterMessageReader;
import dev.tape.engine.book.BookDelta;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.service.SessionReplay;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Every detector against a hand-built sequence that should fire it and one that should not.
 *
 * <p>The fixtures are committed LOBSTER-format message files under
 * {@code golden/detectors/}, small enough to read line by line. That is deliberate and is the
 * repository's rule for reconstruction (`AGENTS.md` §2): a golden file nobody can read is a golden
 * file nobody can review, and a detector fixture that cannot be read cannot be argued with.
 *
 * <p><b>The near-miss files are the valuable half.</b> Any rule can be made to fire. Each near miss
 * is the firing sequence with exactly one ingredient removed -- half the ladder withdrawn instead
 * of three quarters, the spoof replaced instead of abandoned, the stuffing burst that actually
 * trades -- so a threshold quietly loosened until everything matches shows up here as a test that
 * fails rather than as a scan that finds more.
 *
 * <p>The book is reconstructed through the real {@link SessionReplay} and the real
 * {@link OrderBook}. Neither is stubbed, per {@code AGENTS.md} §2.
 */
class DetectorGoldenTest {

    private final SurveillanceConfig config = SurveillanceConfig.defaults();

    @ParameterizedTest
    @EnumSource(DetectorType.class)
    void firesOnItsOwnFixture(DetectorType type) {
        List<Alert> alerts = run(fixture(type, "fires"));

        assertThat(alerts)
                .as("%s should fire on golden/detectors/%s-fires.csv", type, type.wireName())
                .isNotEmpty();
        assertThat(alerts).allSatisfy(alert -> assertThat(alert.type()).isEqualTo(type));
    }

    @ParameterizedTest
    @EnumSource(DetectorType.class)
    void staysSilentOnItsNearMiss(DetectorType type) {
        List<Alert> alerts = run(fixture(type, "near-miss"));

        assertThat(alerts)
                .as("%s must not fire on golden/detectors/%s-near-miss.csv", type, type.wireName())
                .isEmpty();
    }

    @Test
    void layeringSpansTheWholePatternFromFirstPlacementToLastCancellation() {
        // A reviewer seeking to an alert must land at the start of the story, not at its end.
        Alert alert = only(run(fixture(DetectorType.LAYERING, "fires")));

        assertThat(alert.seqStart()).isEqualTo(5);
        assertThat(alert.seqEnd()).isEqualTo(12);
        assertThat(alert.timestampStartNanos()).isEqualTo(34_203_000_000_000L);
        assertThat(alert.timestampEndNanos()).isEqualTo(34_203_800_000_000L);
    }

    @Test
    void layeringEvidenceNamesEveryOrderInTheStack() {
        Alert alert = only(run(fixture(DetectorType.LAYERING, "fires")));

        assertThat(alert.evidence()).isInstanceOf(Evidence.Layering.class);
        Evidence.Layering evidence = (Evidence.Layering) alert.evidence();
        assertThat(evidence.orders())
                .extracting(Evidence.LayeredOrder::orderId)
                .containsExactly(101L, 102L, 103L, 104L);
        // Prices move away from the touch, which is what makes it a ladder rather than quoting.
        assertThat(evidence.orders())
                .extracting(Evidence.LayeredOrder::priceTicks)
                .containsExactly(5_849_800L, 5_849_700L, 5_849_600L, 5_849_500L);
        assertThat(evidence.cancelledOrders()).isEqualTo(3);
        assertThat(evidence.cancelledFraction()).isEqualTo(0.75);
        assertThat(evidence.tradeShares()).isEqualTo(100);
    }

    @Test
    void spoofingEvidenceCarriesTheNumbersTheRuleCompared() {
        Alert alert = only(run(fixture(DetectorType.SPOOFING, "fires")));

        Evidence.Spoofing evidence = (Evidence.Spoofing) alert.evidence();
        assertThat(evidence.orderId()).isEqualTo(201L);
        assertThat(evidence.shares()).isEqualTo(500);
        // 500 shares onto a level already showing 100 is the five-times multiple.
        assertThat(evidence.levelSharesBefore()).isEqualTo(100L);
        assertThat(evidence.sizeMultiple()).isEqualTo(5.0);
        assertThat(evidence.distanceFromTouchTicks()).isZero();
        assertThat(evidence.lifetimeNanos()).isEqualTo(300_000_000L);
        // The bid rose two cents while the order rested; mid is bid+ask, so that is 200 half-ticks.
        assertThat(evidence.midMoveHalfTicks()).isEqualTo(200L);
    }

    @Test
    void quoteStuffingReportsTheLevelItGroupedBy() {
        // The grouping proxy is a price, never a participant -- LOBSTER has no participant id.
        Alert alert = only(run(fixture(DetectorType.QUOTE_STUFFING, "fires")));

        Evidence.QuoteStuffing evidence = (Evidence.QuoteStuffing) alert.evidence();
        assertThat(evidence.priceTicks()).isEqualTo(5_849_000L);
        assertThat(evidence.messages()).isEqualTo(50);
        assertThat(evidence.cancels()).isEqualTo(25);
        assertThat(evidence.executions()).isZero();
        assertThat(evidence.fillRatio()).isZero();
    }

    @Test
    void momentumIgnitionMeasuresTheReversalNetOfContinuedAggression() {
        Alert alert = only(run(fixture(DetectorType.MOMENTUM_IGNITION, "fires")));

        Evidence.MomentumIgnition evidence = (Evidence.MomentumIgnition) alert.evidence();
        assertThat(evidence.burstTrades()).isEqualTo(5);
        assertThat(evidence.burstShares()).isEqualTo(2_500L);
        // Five prints walked the ask from 586.00 to 586.25: 25 cents, 2500 half-ticks of mid.
        assertThat(evidence.midMoveHalfTicks()).isEqualTo(2_500L);
        assertThat(evidence.reversalShares()).isEqualTo(1_500L);
    }

    @Test
    void markingTheCloseComparesTheClosingRateAgainstTheSessionsOwn() {
        Alert alert = only(run(fixture(DetectorType.MARKING_THE_CLOSE, "fires")));

        Evidence.MarkingTheClose evidence = (Evidence.MarkingTheClose) alert.evidence();
        assertThat(evidence.closingBuyShares()).isEqualTo(5_000L);
        assertThat(evidence.closingSellShares()).isZero();
        assertThat(evidence.imbalance()).isEqualTo(1.0);
        assertThat(evidence.volumeMultiple()).isGreaterThan(4.0);
        assertThat(evidence.baselineSharesPerMinute()).isPositive();
    }

    @Test
    void producesTheSameAlertsOnEveryRun() {
        // "Same input, same alerts, always" is the claim the whole package rests on, so it is
        // asserted rather than assumed.
        for (DetectorType type : DetectorType.values()) {
            List<Alert> first = run(fixture(type, "fires"));
            List<Alert> second = run(fixture(type, "fires"));
            assertThat(second).isEqualTo(first);
        }
    }

    /** Runs every detector over a fixture and returns what they found, in message order. */
    private List<Alert> run(Path csv) {
        DetectorPipeline pipeline = new DetectorPipeline(config);
        List<Alert> alerts = new ArrayList<>();
        OrderBook book = new OrderBook();
        long lastSeq = 0;
        long lastTimestampNanos = 0;

        try (Stream<MarketMessage> stream = LobsterMessageReader.stream(csv)) {
            for (MarketMessage message : stream.toList()) {
                Long bidBefore = book.bestBidTicks();
                Long askBefore = book.bestAskTicks();
                // A fixture is a message file with no orderbook beside it, so there is no window
                // edge to re-anchor -- which is what a non-windowed feed looks like.
                BookDelta delta = SessionReplay.applyAndReport(book, new SessionMessage(message, null));
                pipeline.observe(
                        new MarketEvent(message, delta, bidBefore, askBefore, book.bestBidTicks(), book.bestAskTicks()),
                        alerts::add);
                lastSeq = message.seq();
                lastTimestampNanos = message.timestampNanos();
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("could not read " + csv, e);
        }
        pipeline.sessionEnded(lastSeq, lastTimestampNanos, alerts::add);
        return alerts;
    }

    private static Alert only(List<Alert> alerts) {
        assertThat(alerts).hasSize(1);
        return alerts.get(0);
    }

    private static Path fixture(DetectorType type, String variant) {
        String name = "/golden/detectors/" + type.wireName() + "-" + variant + ".csv";
        try {
            return Path.of(
                    Objects.requireNonNull(DetectorGoldenTest.class.getResource(name), "missing fixture: " + name)
                            .toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("bad fixture path " + name, e);
        }
    }
}
