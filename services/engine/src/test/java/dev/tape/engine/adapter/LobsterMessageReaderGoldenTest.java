package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Exact field values from the real LOBSTER sample.
 *
 * <p>The fixture {@code golden/lobster/aapl-2012-06-21/message_first_1000.csv} is a byte-identical
 * prefix -- the first 1000 rows -- of
 * {@code AAPL_2012-06-21_34200000_57600000_message_10.csv}, whose provenance and SHA-256 are
 * recorded in {@code docs/data-format.md}. It is committed rather than read from {@code data/}
 * because {@code AGENTS.md} §2 requires test inputs to be reviewable, and {@code data/} is
 * gitignored.
 *
 * <p>The expected values below were read from the file by hand. For reference, the raw lines are:
 *
 * <pre>
 * row 1    34200.004241176,1,16113575,18,5853300,1
 * row 2    34200.00426064,1,16113584,18,5853200,1
 * row 500  34215.204460371,5,0,200,5854100,-1
 * row 1000 34249.086405902,1,18259340,18,5853400,1
 * </pre>
 */
class LobsterMessageReaderGoldenTest {

    private static final String GOLDEN = "/golden/lobster/aapl-2012-06-21/message_first_1000.csv";

    private static Path golden() throws Exception {
        return Path.of(Objects.requireNonNull(
                        LobsterMessageReaderGoldenTest.class.getResource(GOLDEN), "missing golden file: " + GOLDEN)
                .toURI());
    }

    private static List<MarketMessage> readAll() throws Exception {
        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(golden())) {
            return messages.toList();
        }
    }

    @Test
    void parsesEveryRowOfTheFirstThousand() throws Exception {
        assertThat(readAll()).hasSize(1000);
    }

    /**
     * Row 1: {@code 34200.004241176,1,16113575,18,5853300,1}
     *
     * <p>09:30:00.004241176 after midnight; a new limit order for 18 shares at $585.33 on the bid.
     */
    @Test
    void row1MatchesTheFileExactly() throws Exception {
        MarketMessage first = readAll().get(0);

        assertThat(first.seq()).isEqualTo(1L);
        assertThat(first.timestampNanos()).isEqualTo(34_200_004_241_176L);
        assertThat(first.type()).isEqualTo(EventType.NEW_LIMIT_ORDER);
        assertThat(first.orderId()).isEqualTo(16_113_575L);
        assertThat(first.shares()).isEqualTo(18);
        assertThat(first.priceTicks()).isEqualTo(5_853_300L);
        assertThat(first.side()).isEqualTo(Side.BUY);
    }

    /**
     * Row 500: {@code 34215.204460371,5,0,200,5854100,-1}
     *
     * <p>A hidden execution -- note {@code orderId} is the 0 sentinel, and the side is that of the
     * resting hidden sell order, meaning the trade itself was buyer-initiated.
     */
    @Test
    void row500MatchesTheFileExactly() throws Exception {
        MarketMessage row500 = readAll().get(499);

        assertThat(row500.seq()).isEqualTo(500L);
        assertThat(row500.timestampNanos()).isEqualTo(34_215_204_460_371L);
        assertThat(row500.type()).isEqualTo(EventType.HIDDEN_EXECUTION);
        assertThat(row500.orderId()).isZero();
        assertThat(row500.shares()).isEqualTo(200);
        assertThat(row500.priceTicks()).isEqualTo(5_854_100L);
        assertThat(row500.side()).isEqualTo(Side.SELL);
    }

    /** Row 1000: {@code 34249.086405902,1,18259340,18,5853400,1} */
    @Test
    void row1000MatchesTheFileExactly() throws Exception {
        MarketMessage row1000 = readAll().get(999);

        assertThat(row1000.seq()).isEqualTo(1000L);
        assertThat(row1000.timestampNanos()).isEqualTo(34_249_086_405_902L);
        assertThat(row1000.type()).isEqualTo(EventType.NEW_LIMIT_ORDER);
        assertThat(row1000.orderId()).isEqualTo(18_259_340L);
        assertThat(row1000.shares()).isEqualTo(18);
        assertThat(row1000.priceTicks()).isEqualTo(5_853_400L);
        assertThat(row1000.side()).isEqualTo(Side.BUY);
    }

    /**
     * Row 2 is the trailing-zero case, in real data: the file says {@code 34200.00426064} with
     * eight decimal places, which is 34200.004260640 seconds. A parser that assumed nine places
     * would read 34,200,000,426,064 ns here and be wrong by ~3.8 ms.
     */
    @Test
    void row2ProvesFractionalSecondsAreRightPadded() throws Exception {
        MarketMessage row2 = readAll().get(1);

        assertThat(row2.timestampNanos()).isEqualTo(34_200_004_260_640L);
        assertThat(row2.orderId()).isEqualTo(16_113_584L);
    }

    @Test
    void sequenceNumbersRunOneToOneThousandInFileOrder() throws Exception {
        List<MarketMessage> messages = readAll();

        assertThat(messages.get(0).seq()).isEqualTo(1L);
        assertThat(messages.get(999).seq()).isEqualTo(1000L);
        for (int i = 0; i < messages.size(); i++) {
            assertThat(messages.get(i).seq()).isEqualTo(i + 1L);
        }
    }

    @Test
    void timestampsNeverGoBackwards() throws Exception {
        List<MarketMessage> messages = readAll();

        for (int i = 1; i < messages.size(); i++) {
            assertThat(messages.get(i).timestampNanos())
                    .as("row %d must not precede row %d", i + 1, i)
                    .isGreaterThanOrEqualTo(messages.get(i - 1).timestampNanos());
        }
    }

    /** Every price in this window is a plausible AAPL price for 2012-06-21: $577 to $589. */
    @Test
    void pricesStayWithinTheDaysTradingRange() throws Exception {
        assertThat(readAll())
                .allSatisfy(message -> assertThat(message.priceTicks()).isBetween(5_700_000L, 5_900_000L));
    }
}
