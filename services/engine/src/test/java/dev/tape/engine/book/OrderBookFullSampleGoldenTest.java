package dev.tape.engine.book;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The same replay over the entire trading day: 400,391 messages, 400,391 book comparisons.
 *
 * <p>Disabled unless {@code scripts/fetch-data.sh} has been run, because {@code data/} is
 * gitignored and CI has no copy. The committed slice in {@link OrderBookGoldenTest} is what CI
 * enforces; this is the run that actually says the engine is right.
 */
@EnabledIf("sampleIsPresent")
class OrderBookFullSampleGoldenTest {

    private static final Path DIR =
            Path.of("..", "..", "data", "raw", "nasdaq", "AAPL", "2012-06-21").normalize();
    private static final Path MESSAGES = DIR.resolve("AAPL_2012-06-21_34200000_57600000_message_10.csv");
    private static final Path ORDERBOOK = DIR.resolve("AAPL_2012-06-21_34200000_57600000_orderbook_10.csv");

    static boolean sampleIsPresent() {
        return Files.isReadable(MESSAGES) && Files.isReadable(ORDERBOOK);
    }

    @Test
    void reproducesEveryOrderbookRowOfTheFullTradingDay() throws Exception {
        LobsterReplay.Result result = LobsterReplay.replay(MESSAGES, ORDERBOOK);

        if (!result.matched()) {
            throw new AssertionError(result.divergence().describe());
        }
        assertThat(result.rowsCompared()).isEqualTo(400_391L);
    }
}
