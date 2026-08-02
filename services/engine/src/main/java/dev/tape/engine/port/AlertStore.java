package dev.tape.engine.port;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.surveillance.Alert;
import java.util.List;

/**
 * Where detector output lives.
 *
 * <p>Depends on {@code surveillance} for the same reason it depends on {@code model}: both are pure
 * value layers, and an alert is a domain fact rather than a storage concern.
 */
public interface AlertStore {

    /**
     * Replaces every alert for a session with this list.
     *
     * <p>Replace rather than append, and that is the whole idempotence story. Detection is
     * deterministic -- same input, same alerts -- so re-scanning a session must leave the table
     * exactly as a first scan would, not with two copies of everything. A caller that wants the
     * previous run's output should read it before scanning again.
     */
    void replaceSession(SessionRef session, List<Alert> alerts);

    /** Every alert for a session, ordered by where its pattern began, then by detector. */
    List<StoredAlert> findBySession(SessionRef session);

    long count(SessionRef session);
}
