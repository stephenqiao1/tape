package dev.tape.engine.service;

import dev.tape.engine.adapter.BookImageCodec;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.observability.TapeObservation;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import io.micrometer.observation.ObservationRegistry;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Jumps to the book as it stood at an arbitrary point in a session.
 *
 * <p>Restores the newest snapshot at or before the target and replays only what happened since, so
 * the cost is bounded by the snapshot interval rather than by how far into the day the target sits.
 * Replaying from message zero every time a user drags a scrubber is what this exists to avoid.
 *
 * <p>Exact to the message: the forward replay uses {@link SessionReplay}, the same step the
 * snapshots were built with, so seeking to a point produces the book that a full replay to that
 * point produces -- not an approximation of it.
 */
public final class SeekService {

    private final MessageStore messages;
    private final SnapshotStore snapshots;
    private final ObservationRegistry observations;

    /** Unobserved. What tests build, and what a caller with no monitoring wants. */
    public SeekService(MessageStore messages, SnapshotStore snapshots) {
        this(messages, snapshots, ObservationRegistry.NOOP);
    }

    public SeekService(MessageStore messages, SnapshotStore snapshots, ObservationRegistry observations) {
        this.messages = messages;
        this.snapshots = snapshots;
        this.observations = observations;
    }

    /** The book at a point in time, and how it was reached. */
    public record Seek(OrderBook book, long seq, long snapshotSeq, int messagesReplayed) {}

    /**
     * The book after every message at or before {@code timestampNanos}.
     *
     * <p>Timestamps are not unique -- several events can share one -- and this includes all of
     * them. "The book at time T" that stopped halfway through a timestamp would depend on file
     * order in a way no caller could predict.
     *
     * @throws NoSuchElementException if the session holds nothing at or before that time, or has no
     *     opening snapshot. Both mean the caller is asking about data that was never loaded, which
     *     is worth saying rather than answering with an empty book.
     */
    public Seek seekTo(String symbol, LocalDate sessionDate, long timestampNanos) {
        // Observed here rather than in the replay source that calls it: this is where the two
        // round trips and the forward replay happen, so this is the span whose duration means
        // something. A scrub that feels slow is answered by this timer.
        return TapeObservation.observe(
                observations, TapeObservation.SEEK, symbol, () -> seek(symbol, sessionDate, timestampNanos));
    }

    private Seek seek(String symbol, LocalDate sessionDate, long timestampNanos) {
        SessionRef session = new SessionRef(symbol, sessionDate);

        OptionalLong target = messages.lastSeqAtOrBefore(session, timestampNanos);
        if (target.isEmpty()) {
            throw new NoSuchElementException("no messages at or before " + timestampNanos + " ns for " + session);
        }
        long targetSeq = target.getAsLong();

        Optional<StoredSnapshot> nearest = snapshots.latestAtOrBefore(session, targetSeq);
        if (nearest.isEmpty()) {
            throw new NoSuchElementException("no snapshot at or before seq " + targetSeq + " for " + session
                    + "; the session was ingested without its opening book");
        }
        StoredSnapshot snapshot = nearest.get();
        if (snapshot.formatVersion() != BookImageCodec.FORMAT_VERSION) {
            throw new IllegalStateException("snapshot at seq " + snapshot.seq() + " for " + session + " is format "
                    + snapshot.formatVersion() + "; this build reads " + BookImageCodec.FORMAT_VERSION
                    + ". Rebuild snapshots rather than decoding it as if it matched.");
        }

        OrderBook book = OrderBook.restore(BookImageCodec.decode(snapshot.image()));
        List<SessionMessage> forward = messages.range(session, snapshot.seq(), targetSeq);
        for (SessionMessage message : forward) {
            SessionReplay.apply(book, message);
        }
        return new Seek(book, targetSeq, snapshot.seq(), forward.size());
    }
}
