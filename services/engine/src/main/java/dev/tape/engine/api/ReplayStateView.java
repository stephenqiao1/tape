package dev.tape.engine.api;

import dev.tape.engine.replay.PlaybackState;
import dev.tape.engine.replay.StateFrame;
import java.time.LocalDate;

/**
 * What the REST control endpoint answers with: the same facts as a STATE frame.
 *
 * <p>A separate type rather than the frame itself, because the frame's encoding is
 * {@link dev.tape.engine.replay.FrameCodec}'s business and is expected to become binary. A REST
 * caller asked for JSON and should not start receiving protobuf because the socket protocol
 * changed. The fields are deliberately identical, so {@code docs/protocol.md} documents both.
 */
public record ReplayStateView(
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
        long frameSeq) {

    public static ReplayStateView of(StateFrame frame) {
        return new ReplayStateView(
                frame.sessionId(),
                frame.symbol(),
                frame.sessionDate(),
                frame.state(),
                frame.speed(),
                frame.positionNanos(),
                frame.firstTimestampNanos(),
                frame.lastTimestampNanos(),
                frame.seq(),
                frame.messagesReplayed(),
                frame.messagesPerSecond(),
                frame.droppedFrames(),
                frame.lagging(),
                frame.frameSeq());
    }
}
