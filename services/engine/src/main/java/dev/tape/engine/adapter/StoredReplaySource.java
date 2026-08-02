package dev.tape.engine.adapter;

import dev.tape.engine.model.ReplayAnchor;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.ReplaySource;
import dev.tape.engine.service.SeekService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.OptionalLong;

/**
 * A replay fed from the database.
 *
 * <p>Positioning goes through {@link SeekService}, so a replay lands on exactly the book a full
 * reconstruction would have produced -- not an approximation, and not a second implementation of
 * the same walk. Reading forward pages through {@link MessageStore} a few thousand rows at a time.
 *
 * <h2>Bounds</h2>
 *
 * <p>The buffer holds at most one page of messages, whatever the session length and however
 * far apart two positions are. Every read the replay engine makes is limited by an explicit count,
 * and every read this class makes is limited by a seq window, so nothing here is sized by the data.
 *
 * <p><b>Not thread-safe.</b> The cursor is mutable state owned by the one thread that ticks the
 * replay; see {@link ReplaySource}.
 */
public final class StoredReplaySource implements ReplaySource {

    /** Rows per round trip. At 20 ticks a second this is several seconds of a busy session. */
    private static final int DEFAULT_PAGE_SIZE = 4096;

    private final MessageStore messages;
    private final SeekService seekService;
    private final SessionRef session;
    private final int pageSize;
    private final long firstTimestampNanos;
    private final long lastTimestampNanos;
    private final long lastSeq;

    /** Unread messages already fetched. Never longer than {@link #pageSize}. */
    private final ArrayDeque<SessionMessage> buffer = new ArrayDeque<>();

    /** Seq of the last message handed out. */
    private long cursorSeq;

    /** Seq the buffer has been filled through. Ahead of {@link #cursorSeq} by the buffer's contents. */
    private long fetchedThroughSeq;

    /**
     * @throws NoSuchElementException if nothing has been ingested for this session. An empty replay
     *     would be indistinguishable from a day on which the symbol did not trade.
     */
    public StoredReplaySource(MessageStore messages, SeekService seekService, SessionRef session) {
        this(messages, seekService, session, DEFAULT_PAGE_SIZE);
    }

    /**
     * @param pageSize rows per round trip. Package-private, and there for one reason: a test needs
     *     a session long enough to cross several page boundaries, and the committed golden slice is
     *     shorter than the production page. Shrinking the page is cheaper and more honest than
     *     committing a 4,000-row fixture to prove paging works.
     */
    StoredReplaySource(MessageStore messages, SeekService seekService, SessionRef session, int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be positive, got: " + pageSize);
        }
        this.messages = messages;
        this.seekService = seekService;
        this.session = session;
        this.pageSize = pageSize;

        OptionalLong last = messages.lastSeqAtOrBefore(session, Long.MAX_VALUE);
        if (last.isEmpty()) {
            throw new NoSuchElementException("no messages ingested for " + session);
        }
        this.lastSeq = last.getAsLong();
        this.lastTimestampNanos = timestampOf(lastSeq);
        // Ingest numbers a session's messages from 1 in file order (see LobsterMessageReader), and
        // the opening snapshot is written at seq 1. Asking for seq 1 rather than "the minimum" is
        // therefore exact, and its absence means the session was loaded by something that did not
        // follow that rule -- worth saying out loud rather than starting the replay mid-session.
        this.firstTimestampNanos = timestampOf(1L);
    }

    private long timestampOf(long seq) {
        List<SessionMessage> one = messages.range(session, seq - 1, seq);
        if (one.isEmpty()) {
            throw new NoSuchElementException("no message at seq " + seq + " for " + session
                    + "; ingest numbers messages contiguously from 1, so this session is not intact");
        }
        return one.get(0).timestampNanos();
    }

    @Override
    public ReplayAnchor open() {
        return at(firstTimestampNanos);
    }

    @Override
    public ReplayAnchor at(long timestampNanos) {
        long target = Math.clamp(timestampNanos, firstTimestampNanos, lastTimestampNanos);
        SeekService.Seek seek = seekService.seekTo(session.symbol(), session.sessionDate(), target);
        rewindTo(seek.seq());
        // The anchor's position is the target, not the seq's own timestamp: seeking to a moment
        // between two messages must stay there, or repeated seeks would creep backwards.
        return new ReplayAnchor(seek.book(), seek.seq(), target);
    }

    @Override
    public List<SessionMessage> next(long throughTimestampNanos, int limit) {
        return drain(limit, throughTimestampNanos);
    }

    @Override
    public List<SessionMessage> next(int count) {
        return drain(count, Long.MAX_VALUE);
    }

    private List<SessionMessage> drain(int limit, long throughTimestampNanos) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive, got: " + limit);
        }
        List<SessionMessage> out = new ArrayList<>(Math.min(limit, pageSize));
        while (out.size() < limit) {
            if (buffer.isEmpty()) {
                fill();
                if (buffer.isEmpty()) {
                    break;
                }
            }
            SessionMessage head = buffer.peekFirst();
            if (head.timestampNanos() > throughTimestampNanos) {
                break;
            }
            buffer.removeFirst();
            out.add(head);
            cursorSeq = head.seq();
        }
        return out;
    }

    private void fill() {
        while (buffer.isEmpty() && fetchedThroughSeq < lastSeq) {
            long through = Math.min(fetchedThroughSeq + pageSize, lastSeq);
            List<SessionMessage> page = messages.range(session, fetchedThroughSeq, through);
            fetchedThroughSeq =
                    page.isEmpty() ? through : page.get(page.size() - 1).seq();
            buffer.addAll(page);
        }
    }

    private void rewindTo(long seq) {
        cursorSeq = seq;
        fetchedThroughSeq = seq;
        buffer.clear();
    }

    @Override
    public long firstTimestampNanos() {
        return firstTimestampNanos;
    }

    @Override
    public long lastTimestampNanos() {
        return lastTimestampNanos;
    }

    /** Seq of the last message handed out. Exposed for the same reason a cursor ever is: tests. */
    public long cursorSeq() {
        return cursorSeq;
    }

    @Override
    public void close() {
        // Nothing to release: connections come from the pool per query and go straight back.
        buffer.clear();
    }
}
