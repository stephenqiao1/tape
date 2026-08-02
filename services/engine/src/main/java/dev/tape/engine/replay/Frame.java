package dev.tape.engine.replay;

/**
 * One message from a replay to a client.
 *
 * <p>Sealed on purpose: a codec that switches over the permitted subtypes stops compiling when a
 * sixth frame type is added, which is the only reliable way to keep {@code docs/protocol.md} and
 * the encoder from drifting apart.
 *
 * <p>Every frame carries two coordinates, and both matter:
 *
 * <ul>
 *   <li>{@link #frameSeq()} -- position in this connection's frame stream. Strictly increasing. A
 *       gap means the client was too slow and frames were discarded; a {@link SnapshotFrame}
 *       follows, and until it arrives the client's book is stale. This is the whole backpressure
 *       signal.
 *   <li>{@link #sessionTimestampNanos()} -- where the replay stands in the trading session,
 *       nanoseconds after midnight. Not wall-clock time and unrelated to it: at 100x these advance
 *       a hundred times faster than the client's own clock, and after a backward seek they go down.
 * </ul>
 */
public sealed interface Frame permits SnapshotFrame, DeltaFrame, TradesFrame, AlertFrame, StateFrame {

    /** Position in this connection's frame stream. Strictly increasing; gaps mean dropped frames. */
    long frameSeq();

    /** The replay's position in the session when this frame was produced, nanoseconds after midnight. */
    long sessionTimestampNanos();

    /** Discriminator, matching the {@code type} field on the wire. */
    FrameType type();
}
