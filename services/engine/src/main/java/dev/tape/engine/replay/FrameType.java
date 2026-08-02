package dev.tape.engine.replay;

/**
 * The five things a replay can send.
 *
 * <p>The constant name is the wire value of a frame's {@code type} field. Renaming one is a
 * protocol break; see {@code docs/protocol.md}.
 */
public enum FrameType {

    /** A full top-N book. Sent on connect, after every seek, and to resynchronise a slow client. */
    SNAPSHOT,

    /** Level changes since the previous frame, coalesced to one entry per price. */
    DELTA,

    /** Executions that happened in this window, for the tape. */
    TRADES,

    /** A surveillance event. Nothing emits these yet -- phase 7. */
    ALERT,

    /** Position, speed, playback state and throughput. */
    STATE
}
