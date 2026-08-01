package dev.tape.engine.model;

import java.util.Objects;

/**
 * A message together with the window edge that accompanied it, if the feed is windowed.
 *
 * @param message the event itself.
 * @param edge the extract's deepest visible level at this point, or {@code null} for a feed that is
 *     not windowed and therefore has no edge to report. Null rather than a sentinel, because
 *     "there is no edge" and "the edge is zero" are different claims.
 */
public record SessionMessage(MarketMessage message, WindowEdge edge) {

    public SessionMessage {
        Objects.requireNonNull(message, "message");
    }

    public long seq() {
        return message.seq();
    }

    public long timestampNanos() {
        return message.timestampNanos();
    }

    public boolean hasEdge() {
        return edge != null;
    }
}
