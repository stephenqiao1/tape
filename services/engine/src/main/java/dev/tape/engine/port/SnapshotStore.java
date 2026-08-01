package dev.tape.engine.port;

import dev.tape.engine.model.SessionRef;
import java.util.Optional;

/** Where periodic book images live. */
public interface SnapshotStore {

    /** Records the book as it stood immediately after {@code seq}. */
    void save(SessionRef session, StoredSnapshot snapshot);

    /**
     * The newest snapshot at or before {@code seq}, or empty when none has been taken yet -- in
     * which case a caller must replay from the start of the session.
     */
    Optional<StoredSnapshot> latestAtOrBefore(SessionRef session, long seq);

    /** How many snapshots the session holds. */
    long count(SessionRef session);
}
