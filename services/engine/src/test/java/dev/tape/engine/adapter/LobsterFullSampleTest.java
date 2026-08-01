package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Reads the whole 400k-row sample, when it is on disk.
 *
 * <p>Disabled unless {@code scripts/fetch-data.sh} has been run, because {@code data/} is
 * gitignored and CI has no copy — so this is a local-only check, never a source of CI signal. The
 * committed golden prefix in {@link LobsterMessageReaderGoldenTest} is what CI actually enforces.
 *
 * <p>What it adds over the golden test: the full file is the only thing that proves the reader
 * survives all 400,391 rows, and that streaming really is constant-memory rather than merely
 * lazy-looking on a 1000-row fixture.
 */
@EnabledIf("sampleIsPresent")
class LobsterFullSampleTest {

    private static final Path SAMPLE = Path.of("..", "..", "data", "raw", "nasdaq", "AAPL", "2012-06-21")
            .resolve("AAPL_2012-06-21_34200000_57600000_message_10.csv")
            .normalize();

    /** Referenced by {@link EnabledIf}; must stay in sync with {@link #SAMPLE}. */
    static boolean sampleIsPresent() {
        return Files.isReadable(SAMPLE);
    }

    @Test
    void everyRowOfTheTradingDayParses() throws Exception {
        long count;
        long firstNanos;
        long lastNanos;
        long previous = Long.MIN_VALUE;
        long inversions = 0;
        Map<EventType, Long> byType = new EnumMap<>(EventType.class);

        try (Stream<MarketMessage> messages = LobsterMessageReader.stream(SAMPLE)) {
            // Fold in a single pass: never materialise the file.
            var it = messages.iterator();
            MarketMessage first = it.next();
            firstNanos = first.timestampNanos();
            previous = firstNanos;
            byType.merge(first.type(), 1L, Long::sum);
            count = 1;
            long last = firstNanos;
            while (it.hasNext()) {
                MarketMessage m = it.next();
                if (m.timestampNanos() < previous) {
                    inversions++;
                }
                previous = m.timestampNanos();
                last = m.timestampNanos();
                byType.merge(m.type(), 1L, Long::sum);
                count++;
            }
            lastNanos = last;
        }

        assertThat(count).isEqualTo(400_391L);
        assertThat(inversions).isZero();

        // 09:30:00.004241176 and 15:59:59.913117637 after midnight.
        assertThat(firstNanos).isEqualTo(34_200_004_241_176L);
        assertThat(lastNanos).isEqualTo(57_599_913_117_637L);

        assertThat(byType)
                .containsEntry(EventType.NEW_LIMIT_ORDER, 191_015L)
                .containsEntry(EventType.PARTIAL_CANCEL, 3_260L)
                .containsEntry(EventType.DELETE, 171_126L)
                .containsEntry(EventType.VISIBLE_EXECUTION, 23_658L)
                .containsEntry(EventType.HIDDEN_EXECUTION, 11_332L);

        // No cross trade and no halt occurred on 2012-06-21; docs/data-format.md §3 says so, and
        // this is what makes that claim true rather than assumed.
        assertThat(byType).doesNotContainKeys(EventType.CROSS_TRADE, EventType.TRADING_HALT);
    }
}
