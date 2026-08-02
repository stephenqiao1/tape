package dev.tape.engine.model;

import dev.tape.engine.book.OrderBook;
import java.util.Objects;

/**
 * A book, and where in a session it sits.
 *
 * <p>What a {@link dev.tape.engine.port.ReplaySource} hands back when it is asked to position
 * itself: the reconstructed book plus the coordinates that produced it, so a caller can report
 * where it landed without asking a second question.
 *
 * <p>The book is mutable and is handed over, not shared -- the source keeps no reference to it
 * after returning. A replay session applies messages straight to it.
 *
 * @param book the book after every message at or before {@code timestampNanos}.
 * @param seq seq of the last message applied to reach that state.
 * @param timestampNanos the point in the session this book describes. This is the position the
 *     caller asked for, not necessarily the timestamp of message {@code seq}: seeking to a moment
 *     between two messages is legitimate and must not silently snap backwards, or repeated seeks
 *     to the same target would drift.
 */
public record ReplayAnchor(OrderBook book, long seq, long timestampNanos) {

    public ReplayAnchor {
        Objects.requireNonNull(book, "book");
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must not be negative, got: " + timestampNanos);
        }
    }
}
