package dev.tape.engine.port;

import dev.tape.engine.model.SessionRef;

/**
 * Opens a {@link ReplaySource} for a stored session.
 *
 * <p>A separate port from {@link ReplaySource} because a source is stateful and per-replay, while
 * the thing that knows how to build one is a long-lived singleton holding a connection pool.
 */
public interface ReplaySourceFactory {

    /**
     * Opens a source over a session that has already been ingested.
     *
     * @throws java.util.NoSuchElementException if nothing has been loaded for that symbol and date.
     *     Answering with an empty replay would look like a session that traded nothing.
     */
    ReplaySource open(SessionRef session);
}
