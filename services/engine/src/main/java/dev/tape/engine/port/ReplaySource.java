package dev.tape.engine.port;

import dev.tape.engine.model.ReplayAnchor;
import dev.tape.engine.model.SessionMessage;
import java.util.List;

/**
 * Where a replay gets its book and the messages that move it.
 *
 * <p>Stateful: a source carries a cursor. {@link #open()} and {@link #at(long)} place it; the
 * {@code next} methods consume forward from it and advance it. That is what lets a replay pull
 * "everything up to session time T" without restating where it already is, and what lets a step
 * command take exactly N messages without knowing their timestamps.
 *
 * <p><b>Confined to one thread.</b> A source is owned by the replay that opened it and is not
 * thread-safe. Sharing one across replays would interleave two cursors into nonsense.
 *
 * <p>Every read is bounded by an explicit limit, so no implementation may return a result set
 * sized by how far apart two timestamps happen to be.
 */
public interface ReplaySource extends AutoCloseable {

    /** Positions at the start of the session and returns the opening book. */
    ReplayAnchor open();

    /**
     * Positions at {@code timestampNanos} and returns the book as it stood there.
     *
     * <p>The target is clamped into {@code [firstTimestampNanos, lastTimestampNanos]} rather than
     * rejected: a scrubber dragged past either end means "the beginning" or "the end".
     */
    ReplayAnchor at(long timestampNanos);

    /**
     * Up to {@code limit} messages after the cursor whose timestamp is at or before {@code
     * throughTimestampNanos}, in seq order. Advances the cursor past what it returns.
     *
     * <p>Returning exactly {@code limit} messages is how a source says "there may be more" -- the
     * caller is expected to notice it did not reach {@code throughTimestampNanos} and to slow down
     * rather than ask again immediately.
     */
    List<SessionMessage> next(long throughTimestampNanos, int limit);

    /**
     * The next {@code count} messages after the cursor regardless of their timestamps, in seq
     * order. Shorter than {@code count} only at the end of the session.
     */
    List<SessionMessage> next(int count);

    /** Timestamp of the session's first message. */
    long firstTimestampNanos();

    /** Timestamp of the session's last message. */
    long lastTimestampNanos();

    @Override
    void close();
}
