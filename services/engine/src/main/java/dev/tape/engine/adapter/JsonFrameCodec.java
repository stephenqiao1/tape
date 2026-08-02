package dev.tape.engine.adapter;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import dev.tape.engine.book.BookLevel;
import dev.tape.engine.replay.AlertFrame;
import dev.tape.engine.replay.DeltaFrame;
import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.FrameCodec;
import dev.tape.engine.replay.LevelUpdate;
import dev.tape.engine.replay.SnapshotFrame;
import dev.tape.engine.replay.StateFrame;
import dev.tape.engine.replay.TradePrint;
import dev.tape.engine.replay.TradesFrame;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * The JSON wire encoding, written by hand against the streaming API.
 *
 * <p>Hand-written rather than reflective, for one reason: {@code docs/protocol.md} is a contract,
 * and a contract that is the accidental shape of a record's components changes whenever someone
 * renames a field. Here the wire format is a switch that a human reads next to the document, and
 * the {@code sealed} {@link Frame} hierarchy means adding a sixth frame type stops this compiling
 * until it is encoded and documented too.
 *
 * <p>Cheap where it matters: no {@code ObjectMapper}, no annotations on the replay package, no
 * intermediate tree. One {@code JsonGenerator} straight into a byte array per frame.
 *
 * <p>Thread-safe. {@link JsonFactory} is, and nothing else is held.
 */
public final class JsonFrameCodec implements FrameCodec {

    /** Frames run a few hundred bytes; a snapshot at depth 10 is around 700. */
    private static final int INITIAL_BUFFER_BYTES = 1024;

    private final JsonFactory factory = new JsonFactory();

    @Override
    public String name() {
        return "json";
    }

    @Override
    public boolean isText() {
        return true;
    }

    @Override
    public byte[] encode(Frame frame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(INITIAL_BUFFER_BYTES);
        try (JsonGenerator json = factory.createGenerator(out)) {
            json.writeStartObject();
            json.writeStringField("type", frame.type().name());
            json.writeNumberField("frameSeq", frame.frameSeq());
            json.writeNumberField("sessionTimestampNanos", frame.sessionTimestampNanos());
            switch (frame) {
                case SnapshotFrame snapshot -> writeSnapshot(json, snapshot);
                case DeltaFrame delta -> writeDelta(json, delta);
                case TradesFrame trades -> writeTrades(json, trades);
                case AlertFrame alert -> writeAlert(json, alert);
                case StateFrame state -> writeState(json, state);
            }
            json.writeEndObject();
        } catch (IOException e) {
            // A ByteArrayOutputStream does not fail, so this means the generator itself did --
            // a bug here, not a client problem. Surfacing it closes the connection with a
            // reason rather than quietly sending a truncated frame.
            throw new UncheckedIOException("could not encode " + frame.type() + " frame " + frame.frameSeq(), e);
        }
        return out.toByteArray();
    }

    private static void writeSnapshot(JsonGenerator json, SnapshotFrame frame) throws IOException {
        json.writeNumberField("seq", frame.seq());
        json.writeNumberField("depth", frame.depth());
        writeLevels(json, "bids", frame.bids());
        writeLevels(json, "asks", frame.asks());
    }

    private static void writeLevels(JsonGenerator json, String field, List<BookLevel> levels) throws IOException {
        json.writeArrayFieldStart(field);
        for (BookLevel level : levels) {
            json.writeStartObject();
            json.writeNumberField("priceTicks", level.priceTicks());
            json.writeNumberField("shares", level.shares());
            json.writeEndObject();
        }
        json.writeEndArray();
    }

    private static void writeDelta(JsonGenerator json, DeltaFrame frame) throws IOException {
        json.writeNumberField("seq", frame.seq());
        json.writeNumberField("messages", frame.messages());
        json.writeArrayFieldStart("changes");
        for (LevelUpdate change : frame.changes()) {
            json.writeStartObject();
            json.writeStringField("side", change.side().name());
            json.writeNumberField("priceTicks", change.priceTicks());
            json.writeNumberField("shares", change.shares());
            json.writeEndObject();
        }
        json.writeEndArray();
    }

    private static void writeTrades(JsonGenerator json, TradesFrame frame) throws IOException {
        json.writeNumberField("omitted", frame.omitted());
        json.writeArrayFieldStart("trades");
        for (TradePrint print : frame.trades()) {
            json.writeStartObject();
            json.writeNumberField("seq", print.seq());
            json.writeNumberField("timestampNanos", print.timestampNanos());
            json.writeNumberField("priceTicks", print.priceTicks());
            json.writeNumberField("shares", print.shares());
            json.writeStringField("aggressorSide", print.aggressorSide().name());
            json.writeBooleanField("hidden", print.hidden());
            json.writeEndObject();
        }
        json.writeEndArray();
    }

    private static void writeAlert(JsonGenerator json, AlertFrame frame) throws IOException {
        json.writeNumberField("seq", frame.seq());
        json.writeStringField("rule", frame.rule());
        json.writeStringField("severity", frame.severity().name());
        json.writeStringField("summary", frame.summary());
    }

    private static void writeState(JsonGenerator json, StateFrame frame) throws IOException {
        json.writeStringField("sessionId", frame.sessionId());
        json.writeStringField("symbol", frame.symbol());
        json.writeStringField("sessionDate", frame.sessionDate().toString());
        json.writeStringField("state", frame.state().name());
        json.writeNumberField("speed", frame.speed());
        json.writeNumberField("positionNanos", frame.positionNanos());
        json.writeNumberField("firstTimestampNanos", frame.firstTimestampNanos());
        json.writeNumberField("lastTimestampNanos", frame.lastTimestampNanos());
        json.writeNumberField("seq", frame.seq());
        json.writeNumberField("messagesReplayed", frame.messagesReplayed());
        json.writeNumberField("messagesPerSecond", frame.messagesPerSecond());
        json.writeNumberField("droppedFrames", frame.droppedFrames());
        json.writeBooleanField("lagging", frame.lagging());
        json.writeNumberField("tickIntervalNanos", frame.tickIntervalNanos());
        json.writeNumberField("depth", frame.depth());
    }
}
