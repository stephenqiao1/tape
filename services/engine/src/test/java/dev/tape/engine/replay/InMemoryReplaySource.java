package dev.tape.engine.replay;

import dev.tape.engine.book.BookImage;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.ReplayAnchor;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.port.ReplaySource;
import dev.tape.engine.service.SessionReplay;
import java.util.List;

/**
 * A replay source over a list of messages, positioning by replaying from the opening book.
 *
 * <p>Deliberately the naive implementation: every seek replays from the start. That is the
 * reference {@link dev.tape.engine.adapter.StoredReplaySource} is an optimisation of, and using it
 * here keeps a replay-engine test about the replay engine. Whether snapshot-accelerated seeking
 * lands on the same book is a different question, and {@code SeekServiceSmallSessionTest} already
 * answers it against a real database, exhaustively.
 *
 * <p>Note that the book core is <em>not</em> stubbed here, per {@code AGENTS.md} §2 -- messages are
 * applied through the real {@link SessionReplay} to a real {@link OrderBook}. Only the storage is
 * in memory.
 */
public final class InMemoryReplaySource implements ReplaySource {

    private final List<SessionMessage> messages;
    private final BookImage opening;

    /** Index of the next message to hand out. */
    private int cursor;

    public InMemoryReplaySource(List<SessionMessage> messages, BookImage opening) {
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("a session with no messages cannot be replayed");
        }
        this.messages = List.copyOf(messages);
        this.opening = opening;
    }

    @Override
    public ReplayAnchor open() {
        return at(firstTimestampNanos());
    }

    @Override
    public ReplayAnchor at(long timestampNanos) {
        long target = Math.clamp(timestampNanos, firstTimestampNanos(), lastTimestampNanos());
        OrderBook book = OrderBook.restore(opening);
        long seq = 0;
        int index = 0;
        while (index < messages.size() && messages.get(index).timestampNanos() <= target) {
            SessionReplay.apply(book, messages.get(index));
            seq = messages.get(index).seq();
            index++;
        }
        cursor = index;
        return new ReplayAnchor(book, seq, target);
    }

    @Override
    public List<SessionMessage> next(long throughTimestampNanos, int limit) {
        int end = cursor;
        while (end < messages.size()
                && end - cursor < limit
                && messages.get(end).timestampNanos() <= throughTimestampNanos) {
            end++;
        }
        return take(end);
    }

    @Override
    public List<SessionMessage> next(int count) {
        return take(Math.min(messages.size(), cursor + count));
    }

    private List<SessionMessage> take(int end) {
        List<SessionMessage> batch = List.copyOf(messages.subList(cursor, end));
        cursor = end;
        return batch;
    }

    @Override
    public long firstTimestampNanos() {
        return messages.get(0).timestampNanos();
    }

    @Override
    public long lastTimestampNanos() {
        return messages.get(messages.size() - 1).timestampNanos();
    }

    @Override
    public void close() {
        // Nothing held.
    }
}
