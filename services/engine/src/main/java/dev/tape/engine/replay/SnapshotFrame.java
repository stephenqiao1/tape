package dev.tape.engine.replay;

import dev.tape.engine.book.BookLevel;
import java.util.List;

/**
 * A complete top-N book. Everything a client needs to draw the ladder from nothing.
 *
 * <p>Sent on connect, after every seek, and whenever a client fell behind and its queued frames
 * were discarded. A client may always replace its book wholesale with this and be exactly right;
 * that is what makes dropping deltas a safe way to shed load.
 *
 * <p>Either list may be shorter than {@code depth}, including empty, when the book does not hold
 * that many levels. No padding and no sentinel prices -- the book core does not invent levels, and
 * neither does this.
 *
 * @param frameSeq position in this connection's frame stream.
 * @param sessionTimestampNanos the replay's position, nanoseconds after midnight.
 * @param seq seq of the last message applied.
 * @param depth levels requested per side. The lists may be shorter; they are never longer.
 * @param bids bid levels, best (highest) first.
 * @param asks ask levels, best (lowest) first.
 */
public record SnapshotFrame(
        long frameSeq, long sessionTimestampNanos, long seq, int depth, List<BookLevel> bids, List<BookLevel> asks)
        implements Frame {

    public SnapshotFrame {
        bids = List.copyOf(bids);
        asks = List.copyOf(asks);
    }

    @Override
    public FrameType type() {
        return FrameType.SNAPSHOT;
    }
}
