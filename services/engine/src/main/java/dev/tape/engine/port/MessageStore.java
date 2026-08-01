package dev.tape.engine.port;

import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import java.util.Iterator;
import java.util.List;
import java.util.OptionalLong;

/** Where normalised messages live. Named for the capability, not the technology. */
public interface MessageStore {

    /**
     * Writes a whole session. The iterator is consumed once and never buffered wholesale, so a
     * caller may stream a file straight through.
     *
     * @return rows written.
     */
    long ingest(SessionRef session, Iterator<SessionMessage> messages);

    /**
     * Messages with {@code fromSeqExclusive < seq <= toSeqInclusive}, in seq order.
     *
     * <p>Bounded by construction: the caller picks the window, and a seek only ever asks for the
     * gap between a snapshot and its target -- at most the snapshot interval.
     */
    List<SessionMessage> range(SessionRef session, long fromSeqExclusive, long toSeqInclusive);

    /**
     * The seq of the last message at or before {@code timestampNanos}, or empty when the session
     * starts after it.
     *
     * <p>Timestamps repeat -- several events can share one -- so this deliberately resolves to the
     * <em>last</em> of a tie. Seeking to a timestamp means "after everything that happened at that
     * instant", which is the only reading that makes a seek reproducible.
     */
    OptionalLong lastSeqAtOrBefore(SessionRef session, long timestampNanos);

    /** How many messages the session holds. */
    long count(SessionRef session);
}
