package dev.tape.engine.service;

import dev.tape.engine.adapter.BookImageCodec;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import java.util.List;
import java.util.Optional;

/**
 * Replays a stored session once, writing a book image every {@code interval} messages.
 *
 * <p>Snapshots are what turn seeking from O(session) into O(interval): a seek restores the newest
 * snapshot at or before its target and replays only the gap. The interval trades storage and build
 * time against seek latency; 10,000 keeps a worst-case seek near 2 ms of replay while costing a few
 * dozen small rows per session.
 */
public final class SnapshotBuilder {

    /** Messages read from the store per round trip. Bounds memory regardless of session length. */
    private static final int PAGE_SIZE = 20_000;

    private final MessageStore messages;
    private final SnapshotStore snapshots;
    private final int interval;

    public SnapshotBuilder(MessageStore messages, SnapshotStore snapshots, int interval) {
        if (interval < 1) {
            throw new IllegalArgumentException("snapshot interval must be positive, got: " + interval);
        }
        this.messages = messages;
        this.snapshots = snapshots;
        this.interval = interval;
    }

    /** What a build did, for the CLI to report. */
    public record Result(long messagesReplayed, long snapshotsWritten, long lastSeq, long imageBytes) {}

    /**
     * Builds snapshots for the whole session, starting from the anchor written at ingest.
     *
     * <p>The anchor is the session's opening book -- liquidity that was resting before the feed
     * began and which no message describes. Without it a replay cannot start, so its absence is an
     * error rather than something to work around.
     */
    public Result build(SessionRef session) {
        Optional<StoredSnapshot> anchor = snapshots.latestAtOrBefore(session, 1L);
        if (anchor.isEmpty()) {
            throw new IllegalStateException(
                    "no opening snapshot for " + session + "; ingest writes one at seq 1, so this session was "
                            + "either never loaded or loaded by an older build");
        }
        StoredSnapshot opening = anchor.get();
        OrderBook book = OrderBook.restore(BookImageCodec.decode(opening.image()));

        long total = messages.count(session);
        long replayed = 0;
        long written = 0;
        long bytes = 0;
        long lastSeq = opening.seq();
        long lastSnapshotSeq = opening.seq();
        long nextSnapshotAt = opening.seq() + interval;

        long cursor = opening.seq();
        while (true) {
            List<SessionMessage> page = messages.range(session, cursor, cursor + PAGE_SIZE);
            if (page.isEmpty()) {
                break;
            }
            for (SessionMessage message : page) {
                SessionReplay.apply(book, message);
                replayed++;
                lastSeq = message.seq();
                if (message.seq() >= nextSnapshotAt) {
                    bytes += write(session, book, message);
                    written++;
                    lastSnapshotSeq = message.seq();
                    nextSnapshotAt = message.seq() + interval;
                }
            }
            cursor = page.get(page.size() - 1).seq();
        }

        // The tail matters: without a snapshot at the end, a seek near the close would
        // replay from the last interval boundary, which is the slowest case there is.
        if (lastSeq > lastSnapshotSeq) {
            bytes += writeAt(session, book, lastSeq, lastTimestamp(session, lastSeq));
            written++;
        }
        if (replayed != total - 1) {
            throw new IllegalStateException("expected to replay " + (total - 1) + " messages after the anchor for "
                    + session + " but replayed " + replayed);
        }
        return new Result(replayed, written, lastSeq, bytes);
    }

    private long lastTimestamp(SessionRef session, long seq) {
        List<SessionMessage> tail = messages.range(session, seq - 1, seq);
        if (tail.isEmpty()) {
            throw new IllegalStateException("message " + seq + " vanished mid-build for " + session);
        }
        return tail.get(0).timestampNanos();
    }

    private long write(SessionRef session, OrderBook book, SessionMessage at) {
        return writeAt(session, book, at.seq(), at.timestampNanos());
    }

    private long writeAt(SessionRef session, OrderBook book, long seq, long timestampNanos) {
        byte[] image = BookImageCodec.encode(book.image());
        snapshots.save(
                session,
                new StoredSnapshot(
                        seq, timestampNanos, BookImageCodec.FORMAT_VERSION, book.restingOrderCount(), image));
        return image.length;
    }
}
