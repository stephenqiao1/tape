package dev.tape.engine.replay;

/**
 * A transport command, as a value.
 *
 * <p>{@link ReplaySession} exposes {@code play()}, {@code pause()} and the rest as methods, but a
 * command arriving over HTTP cannot call them: the session is confined to its tick thread. So a
 * command becomes one of these, is queued, and is applied by {@link ReplaySession#execute} on the
 * thread that owns the session. Sealed, so the dispatch switch stops compiling when a sixth
 * command is added.
 */
public sealed interface ReplayCommand {

    /** Start advancing, or resume. A no-op that still acknowledges when already playing. */
    record Play() implements ReplayCommand {}

    /** Stop advancing but stay where you are. */
    record Pause() implements ReplayCommand {}

    /**
     * Jump to a point in the session. Clamped to the session's bounds rather than rejected -- a
     * scrubber dragged off the end means "the end".
     *
     * @param timestampNanos target position, nanoseconds after midnight.
     */
    record Seek(long timestampNanos) implements ReplayCommand {

        public Seek {
            if (timestampNanos < 0) {
                throw new IllegalArgumentException("timestampNanos must not be negative, got: " + timestampNanos);
            }
        }
    }

    /**
     * Change the playback rate. Takes effect from the current position, so changing speed never
     * moves the replay.
     *
     * @param speed session seconds per wall-clock second; range is enforced by {@link ReplayConfig}.
     */
    record SetSpeed(double speed) implements ReplayCommand {}

    /**
     * Advance exactly {@code messages} messages, ignoring the clock, and pause.
     *
     * <p>The one command whose unit is messages rather than time. Stepping is for reading a
     * sequence event by event, where "advance 5 ms" is meaningless because the interesting five
     * messages might share a timestamp.
     *
     * @param messages how many to apply. At least one.
     */
    record Step(int messages) implements ReplayCommand {

        public Step {
            if (messages < 1) {
                throw new IllegalArgumentException("step must advance at least one message, got: " + messages);
            }
        }
    }
}
