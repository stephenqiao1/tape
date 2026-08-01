package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Spliterator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Parsing rules and laziness, exercised against small fixtures.
 *
 * <p>Exact field values from the real sample are asserted separately, in {@link
 * LobsterMessageReaderGoldenTest}.
 */
class LobsterMessageReaderTest {

    /** Five lines; line 4 is deliberately unparseable. See {@code lazy-probe.csv}. */
    private static final String PROBE = "/fixtures/lobster/lazy-probe.csv";

    private static final Path NO_FILE = Path.of("in-memory");

    private static Path fixture(String resource) throws URISyntaxException {
        return Path.of(Objects.requireNonNull(
                        LobsterMessageReaderTest.class.getResource(resource), "missing test resource: " + resource)
                .toURI());
    }

    // --- laziness -----------------------------------------------------------------

    /**
     * The load-bearing laziness test.
     *
     * <p>Line 4 of the fixture cannot be parsed. Pulling only the first three rows must therefore
     * succeed: if the reader read the whole file up front -- or decoded even one row further than
     * asked -- this would throw.
     *
     * <p>Note on what is deliberately <em>not</em> asserted: counting bytes pulled from the
     * underlying channel would not prove anything at this size, because {@link
     * java.io.BufferedReader} fills an 8 KiB buffer on first read and the whole fixture is 200
     * bytes. Such a test would fail against a perfectly lazy implementation and pass against an
     * eager one -- it measures buffering, not laziness. Demand-driven decoding is the property that
     * actually matters, and it is what this asserts.
     */
    @Test
    void decodesOnlyTheRowsTheConsumerPulls() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(fixture(PROBE))) {
            List<MarketMessage> firstThree = messages.limit(3).toList();

            assertThat(firstThree).hasSize(3);
            assertThat(firstThree).extracting(MarketMessage::seq).containsExactly(1L, 2L, 3L);
            assertThat(firstThree).extracting(MarketMessage::orderId).containsExactly(16113575L, 16113584L, 16113594L);
        }
    }

    /** A stream that had materialised the file would know its size; this one must not. */
    @Test
    void reportsUnknownSizeBecauseNothingIsCountedUpFront() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(fixture(PROBE))) {
            Spliterator<MarketMessage> spliterator = messages.spliterator();

            assertThat(spliterator.getExactSizeIfKnown()).isEqualTo(-1L);
            assertThat(spliterator.hasCharacteristics(Spliterator.SIZED)).isFalse();
            assertThat(spliterator.hasCharacteristics(Spliterator.ORDERED)).isTrue();
        }
    }

    @Test
    void streamIsSequentialSoFileOrderIsPreserved() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(fixture(PROBE))) {
            assertThat(messages.isParallel()).isFalse();
        }
    }

    // --- malformed input surfaces, never gets skipped ------------------------------

    @Test
    void reportsFileAndRowNumberOfAMalformedLine() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(fixture(PROBE))) {
            assertThatThrownBy(messages::toList)
                    .isInstanceOf(MalformedMessageException.class)
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.type(MalformedMessageException.class))
                    .satisfies(e -> {
                        assertThat(e.row()).isEqualTo(4L);
                        assertThat(e.line()).isEqualTo("NOT_A_MESSAGE");
                        assertThat(e.getMessage()).contains("lazy-probe.csv:4");
                    });
        }
    }

    @Test
    void rejectsRowWithTooFewFields() {
        assertThatThrownBy(() -> LobsterMessageReader.parse("34200.5,1,123,18,5853300", 1L, NO_FILE))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("expected 6 fields, found 5");
    }

    @Test
    void rejectsRowWithTooManyFields() {
        assertThatThrownBy(() -> LobsterMessageReader.parse("34200.5,1,123,18,5853300,1,99", 1L, NO_FILE))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("found more");
    }

    @Test
    void rejectsUnknownEventTypeCode() {
        assertThatThrownBy(() -> LobsterMessageReader.parse("34200.5,8,123,18,5853300,1", 7L, NO_FILE))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("unknown LOBSTER event type code: 8");
    }

    @Test
    void rejectsUnknownDirection() {
        assertThatThrownBy(() -> LobsterMessageReader.parse("34200.5,1,123,18,5853300,0", 7L, NO_FILE))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("unknown LOBSTER direction");
    }

    @Test
    void rejectsNonNumericField() {
        assertThatThrownBy(() -> LobsterMessageReader.parse("34200.5,1,12x3,18,5853300,1", 7L, NO_FILE))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("non-numeric character 'x' in order id");
    }

    // --- time conversion: the trailing-zero trap -----------------------------------

    /**
     * LOBSTER strips trailing zeros from the fractional seconds, so the number of decimal places
     * varies row to row (4 to 9 places across the real sample). The fraction must be right-padded
     * to nine digits, not left-padded and not taken as-is.
     */
    @Test
    void rightPadsFractionalSecondsToNanoseconds() {
        assertThat(nanosOf("34200.004241176")).isEqualTo(34_200_004_241_176L);
        assertThat(nanosOf("34200.00426064")).isEqualTo(34_200_004_260_640L);
        assertThat(nanosOf("34200.1")).isEqualTo(34_200_100_000_000L);
        assertThat(nanosOf("34200.000000001")).isEqualTo(34_200_000_000_001L);
    }

    @Test
    void acceptsIntegralTimeAsZeroNanoseconds() {
        assertThat(nanosOf("34200")).isEqualTo(34_200_000_000_000L);
    }

    @Test
    void rejectsSubNanosecondPrecision() {
        assertThatThrownBy(() -> nanosOf("34200.1234567891"))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("at most 9");
    }

    @Test
    void rejectsTrailingDecimalPointWithNoDigits() {
        assertThatThrownBy(() -> nanosOf("34200."))
                .isInstanceOf(MalformedMessageException.class)
                .hasMessageContaining("no fractional digits");
    }

    // --- field semantics ------------------------------------------------------------

    @Test
    void mapsDirectionToTheSideOfTheRestingOrder() {
        assertThat(LobsterMessageReader.parse("34200.5,4,123,18,5853300,-1", 1L, NO_FILE)
                        .side())
                .isEqualTo(Side.SELL);
        assertThat(LobsterMessageReader.parse("34200.5,4,123,18,5853300,1", 1L, NO_FILE)
                        .side())
                .isEqualTo(Side.BUY);
    }

    /** Halt rows overload the price column with a negative sub-code; the parser must allow it. */
    @Test
    void acceptsNegativePriceOnTradingHalt() {
        MarketMessage halt = LobsterMessageReader.parse("34200.5,7,0,0,-1,-1", 1L, NO_FILE);

        assertThat(halt.type()).isEqualTo(EventType.TRADING_HALT);
        assertThat(halt.priceTicks()).isEqualTo(-1L);
        assertThat(halt.orderId()).isZero();
        assertThat(halt.shares()).isZero();
    }

    @Test
    void assignsSequenceNumbersFromFileOrder() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(fixture(PROBE))) {
            assertThat(messages.limit(3)).extracting(MarketMessage::seq).containsExactly(1L, 2L, 3L);
        }
    }

    private static long nanosOf(String time) {
        return LobsterMessageReader.parse(time + ",1,123,18,5853300,1", 1L, NO_FILE)
                .timestampNanos();
    }
}
