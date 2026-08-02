package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import dev.tape.engine.replay.AlertFrame;
import dev.tape.engine.replay.DeltaFrame;
import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.LevelUpdate;
import dev.tape.engine.replay.PlaybackState;
import dev.tape.engine.replay.SnapshotFrame;
import dev.tape.engine.replay.StateFrame;
import dev.tape.engine.replay.TradePrint;
import dev.tape.engine.replay.TradesFrame;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The wire format, asserted byte for byte.
 *
 * <p>Exact strings, not a structural comparison. The expected values here are the same ones printed
 * in {@code docs/protocol.md}, so a field renamed without updating the document fails the build
 * rather than quietly making the document wrong. Brittleness is the feature: a protocol that can
 * change without anyone noticing is a protocol nobody can write a client against.
 */
class JsonFrameCodecTest {

    private static final LocalDate DATE = LocalDate.of(2012, 6, 21);

    private final JsonFrameCodec codec = new JsonFrameCodec();

    @Test
    void announcesItselfAsATextCodecCalledJson() {
        assertThat(codec.name()).isEqualTo("json");
        assertThat(codec.isText()).isTrue();
    }

    @Test
    void encodesASnapshot() {
        Frame frame = new SnapshotFrame(
                1L,
                34_200_000_000_000L,
                1L,
                2,
                List.of(new BookLevel(5_853_300L, 100L), new BookLevel(5_853_200L, 300L)),
                List.of(new BookLevel(5_853_400L, 200L)));

        assertThat(json(frame))
                .isEqualTo("{\"type\":\"SNAPSHOT\",\"frameSeq\":1,\"sessionTimestampNanos\":34200000000000,"
                        + "\"seq\":1,\"depth\":2,"
                        + "\"bids\":[{\"priceTicks\":5853300,\"shares\":100},{\"priceTicks\":5853200,\"shares\":300}],"
                        + "\"asks\":[{\"priceTicks\":5853400,\"shares\":200}]}");
    }

    @Test
    void encodesADelta() {
        Frame frame = new DeltaFrame(
                2L,
                34_200_500_000_000L,
                4_812L,
                1_204,
                List.of(new LevelUpdate(Side.BUY, 5_853_300L, 500L), new LevelUpdate(Side.SELL, 5_853_400L, 0L)));

        assertThat(json(frame))
                .isEqualTo("{\"type\":\"DELTA\",\"frameSeq\":2,\"sessionTimestampNanos\":34200500000000,"
                        + "\"seq\":4812,\"messages\":1204,"
                        + "\"changes\":[{\"side\":\"BUY\",\"priceTicks\":5853300,\"shares\":500},"
                        + "{\"side\":\"SELL\",\"priceTicks\":5853400,\"shares\":0}]}");
    }

    @Test
    void encodesTrades() {
        Frame frame = new TradesFrame(
                3L,
                34_200_500_000_000L,
                List.of(
                        new TradePrint(4_810L, 34_200_499_000_000L, 5_853_300L, 100, Side.SELL, false),
                        new TradePrint(4_811L, 34_200_499_500_000L, 5_853_350L, 50, Side.BUY, true)),
                0);

        assertThat(json(frame))
                .isEqualTo("{\"type\":\"TRADES\",\"frameSeq\":3,\"sessionTimestampNanos\":34200500000000,"
                        + "\"omitted\":0,\"trades\":["
                        + "{\"seq\":4810,\"timestampNanos\":34200499000000,\"priceTicks\":5853300,\"shares\":100,"
                        + "\"aggressorSide\":\"SELL\",\"hidden\":false},"
                        + "{\"seq\":4811,\"timestampNanos\":34200499500000,\"priceTicks\":5853350,\"shares\":50,"
                        + "\"aggressorSide\":\"BUY\",\"hidden\":true}]}");
    }

    @Test
    void encodesAnAlert() {
        // Nothing emits these until phase 7, but the encoding ships now so a client written today
        // is not broken by the first detector that does.
        Frame frame = new AlertFrame(
                4L, 34_201_000_000_000L, 5_003L, "quote-stuffing", AlertSeverity.WARNING, "412 messages in 50 ms");

        assertThat(json(frame))
                .isEqualTo("{\"type\":\"ALERT\",\"frameSeq\":4,\"sessionTimestampNanos\":34201000000000,"
                        + "\"seq\":5003,\"rule\":\"quote-stuffing\",\"severity\":\"WARNING\","
                        + "\"summary\":\"412 messages in 50 ms\"}");
    }

    @Test
    void encodesState() {
        Frame frame = new StateFrame(
                5L,
                34_201_000_000_000L,
                "8f14e45f-ea8f-4b47-9b2a-1c0f5d7e3a21",
                "AAPL",
                DATE,
                PlaybackState.PLAYING,
                10.0,
                34_201_000_000_000L,
                34_200_000_000_000L,
                57_600_000_000_000L,
                5_003L,
                5_002L,
                1_000L,
                0L,
                false,
                50_000_000L,
                10);

        assertThat(json(frame))
                .isEqualTo("{\"type\":\"STATE\",\"frameSeq\":5,\"sessionTimestampNanos\":34201000000000,"
                        + "\"sessionId\":\"8f14e45f-ea8f-4b47-9b2a-1c0f5d7e3a21\",\"symbol\":\"AAPL\","
                        + "\"sessionDate\":\"2012-06-21\",\"state\":\"PLAYING\",\"speed\":10.0,"
                        + "\"positionNanos\":34201000000000,\"firstTimestampNanos\":34200000000000,"
                        + "\"lastTimestampNanos\":57600000000000,\"seq\":5003,\"messagesReplayed\":5002,"
                        + "\"messagesPerSecond\":1000,\"droppedFrames\":0,\"lagging\":false,"
                        + "\"tickIntervalNanos\":50000000,\"depth\":10}");
    }

    @Test
    void writesAnEmptySideAsAnEmptyArrayRatherThanOmittingIt() {
        // A client must be able to tell "no bids" from "the field is missing", so nothing is
        // elided. LOBSTER's +/-9999999999 filler levels are not invented here either.
        Frame frame = new SnapshotFrame(1L, 0L, 0L, 10, List.of(), List.of());

        assertThat(json(frame)).contains("\"bids\":[]").contains("\"asks\":[]");
    }

    @Test
    void keepsFullPrecisionOnTimestampsThatDoNotFitADouble() {
        // 57,599,999,999,999 ns is inside a long and outside a float's exact range. A codec that
        // widened it would silently move the last trade of the day.
        long lateInTheSession = 57_599_999_999_999L;
        Frame frame = new SnapshotFrame(1L, lateInTheSession, 400_391L, 1, List.of(), List.of());

        assertThat(json(frame)).contains("\"sessionTimestampNanos\":57599999999999");
    }

    private String json(Frame frame) {
        return new String(codec.encode(frame), StandardCharsets.UTF_8);
    }
}
