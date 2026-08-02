package dev.tape.engine.replay;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Where the replay is and how it is doing.
 *
 * <p>Sent on connect, after every command, and on a fixed tick cadence -- roughly once a second by
 * default -- so a client that has received no book changes still knows the connection is alive and
 * still knows the position.
 *
 * @param frameSeq position in this connection's frame stream.
 * @param sessionTimestampNanos the replay's position; equal to {@link #positionNanos}.
 * @param sessionId the id to address in {@code POST /api/replay/{sessionId}/command}. Constant for
 *     the life of the connection, and the reason the first STATE frame has to arrive before a
 *     client can control anything.
 * @param symbol the symbol being replayed.
 * @param sessionDate the trading date being replayed.
 * @param state playback state.
 * @param speed session seconds per wall-clock second. A {@code double} because it is a ratio, not
 *     money; prices and sizes on the wire remain integers.
 * @param positionNanos position in the session, nanoseconds after midnight.
 * @param firstTimestampNanos first message timestamp of the session -- the left end of a scrubber.
 * @param lastTimestampNanos last message timestamp -- the right end.
 * @param seq seq of the last message applied.
 * @param messagesReplayed messages applied since the replay opened, across seeks. A work counter,
 *     not a position: seeking backwards does not decrease it.
 * @param messagesPerSecond messages applied per second of <em>wall-clock</em> time, averaged over
 *     the window since the previous STATE frame. This is the "is it keeping up" number: compare it
 *     against what {@link #speed} implies. {@code 0} until a window has elapsed.
 * @param droppedFrames frames discarded on this connection since it opened because the client was
 *     not reading fast enough. Non-zero means the {@link #frameSeq} stream has gaps and at least
 *     one resynchronising {@link SnapshotFrame} was sent.
 * @param lagging true when the last tick hit its per-tick message budget and the replay could not
 *     reach the position the speed called for. The position is still exact; it is just behind.
 * @param tickIntervalNanos the tick cadence, so a client can size its render loop without being
 *     told out of band.
 * @param depth levels per side in a {@link SnapshotFrame}.
 */
public record StateFrame(
        long frameSeq,
        long sessionTimestampNanos,
        String sessionId,
        String symbol,
        LocalDate sessionDate,
        PlaybackState state,
        double speed,
        long positionNanos,
        long firstTimestampNanos,
        long lastTimestampNanos,
        long seq,
        long messagesReplayed,
        long messagesPerSecond,
        long droppedFrames,
        boolean lagging,
        long tickIntervalNanos,
        int depth)
        implements Frame {

    public StateFrame {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(sessionDate, "sessionDate");
        Objects.requireNonNull(state, "state");
    }

    @Override
    public FrameType type() {
        return FrameType.STATE;
    }
}
