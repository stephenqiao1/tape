package dev.tape.engine.book;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Objects;
import org.junit.jupiter.api.Test;

/**
 * Replays the committed golden slice through the book and compares against LOBSTER's own orderbook
 * file after every message.
 *
 * <p>The fixtures are byte-identical 1000-row prefixes of the real sample. CI enforces this one;
 * {@link OrderBookFullSampleGoldenTest} runs the same harness over all 400,391 rows when the full
 * file is on disk.
 */
class OrderBookGoldenTest {

    private static final String MESSAGES = "/golden/lobster/aapl-2012-06-21/message_first_1000.csv";
    private static final String ORDERBOOK = "/golden/lobster/aapl-2012-06-21/orderbook_first_1000.csv";

    private static Path resource(String name) throws Exception {
        return Path.of(
                Objects.requireNonNull(OrderBookGoldenTest.class.getResource(name), "missing golden file: " + name)
                        .toURI());
    }

    @Test
    void reproducesEveryOrderbookRowOfTheGoldenSlice() throws Exception {
        LobsterReplay.Result result = LobsterReplay.replay(resource(MESSAGES), resource(ORDERBOOK));

        if (!result.matched()) {
            throw new AssertionError(result.divergence().describe());
        }
        assertThat(result.rowsCompared()).isEqualTo(1000L);
    }

    @Test
    void consumesPreExistingLiquidityThroughTheUnattributedPool() throws Exception {
        LobsterReplay.Result result = LobsterReplay.replay(resource(MESSAGES), resource(ORDERBOOK));

        // Rows 58, 59, 104 and others delete orders that were resting before the file began.
        // Reaching row 1000 at all means those were absorbed by the pool rather than rejected.
        assertThat(result.book().unmatchedReductions()).isPositive();
    }

    @Test
    void keepsTheIdIndexConsistentWithTheLevelQueuesThroughout() throws Exception {
        LobsterReplay.Result result = LobsterReplay.replay(resource(MESSAGES), resource(ORDERBOOK));

        assertThat(result.book().queuedOrderCount()).isEqualTo(result.book().restingOrderCount());
    }
}
