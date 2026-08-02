package dev.tape.engine.replay;

import java.util.List;

/**
 * Every top-N level that changed since the previous frame, coalesced.
 *
 * <p><b>Coalescing is the point.</b> A tick at 1000x can span fifty seconds of session time and
 * tens of thousands of messages. Sending one frame per message would drown any client and would
 * mostly transmit states that were already superseded before they arrived. So a delta is the
 * <em>difference between two top-N views</em>, taken once per tick: at most one entry per price,
 * at most {@code 4 * depth} entries in total, however many messages went by. {@link #messages}
 * reports how many were applied to produce it, so a client can show throughput honestly.
 *
 * <p>The bound is {@code 4 * depth}, not {@code 2 * depth}: each side can contribute up to
 * {@code depth} levels that changed or appeared <em>and</em> up to {@code depth} that left the
 * view entirely, when a burst replaces a whole side.
 *
 * <p>Computed by diffing the book's top N before and after, not by accumulating per-message
 * changes. That is deliberate: a windowed extract re-anchors its deepest visible level from data
 * the message stream does not carry (see {@code docs/data-format.md} §10), and a delta assembled
 * from messages alone would drift from the book at exactly that edge. Diffing the rendered view
 * cannot drift, because the view is what the client is drawing.
 *
 * <p>Applying these entries to the previous top-N view reproduces {@code OrderBook.snapshot(depth)}
 * exactly. A frame with no changes is not sent at all.
 *
 * @param frameSeq position in this connection's frame stream.
 * @param sessionTimestampNanos the replay's position, nanoseconds after midnight.
 * @param seq seq of the last message applied.
 * @param messages how many messages were applied in this window. Not the number of changes --
 *     coalescing means it is usually far larger.
 * @param changes the levels that moved. Bids first, best price first, then asks. Never empty.
 */
public record DeltaFrame(long frameSeq, long sessionTimestampNanos, long seq, int messages, List<LevelUpdate> changes)
        implements Frame {

    public DeltaFrame {
        changes = List.copyOf(changes);
        if (changes.isEmpty()) {
            throw new IllegalArgumentException("a delta with no changes should not be sent at all");
        }
    }

    @Override
    public FrameType type() {
        return FrameType.DELTA;
    }
}
