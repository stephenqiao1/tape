package dev.tape.engine.port;

import dev.tape.engine.model.SessionRef;
import java.util.List;

/**
 * Where generated explanations and their cost live.
 *
 * <p>Separate from {@link AlertStore} even though both write {@code market.alerts}. The split is
 * the architectural constraint made operational: this interface can only <em>attach</em> text to an
 * alert that already exists. It has no insert, no delete, and no way to change a detector's
 * finding, so a narration run cannot alter the surveillance record it is annotating -- not by
 * accident and not by a future edit that seemed reasonable at the time.
 *
 * <p>Attaching is also what makes narration re-runnable. A scan replaces a session's alerts
 * wholesale, which drops the narratives with them; narrating again re-attaches, and the cache
 * means it costs nothing for the alerts whose evidence did not change.
 */
public interface NarrativeStore {

    /**
     * Attaches each narrative to its alert.
     *
     * <p>One transaction. A half-attached session would leave a cost dashboard reporting a spend
     * that does not match what was actually charged, which is worse than reporting none.
     *
     * @param session scopes the update, so an alert id from another session cannot be written
     *     through by mistake.
     * @throws IllegalArgumentException if any narrative names an alert that is not in this session.
     */
    void attachAll(SessionRef session, List<StoredNarrative> narratives);

    /**
     * Every narrated alert in the session, in alert id order.
     *
     * <p>Bounded by the session's alert count -- a few hundred -- which is the same bound
     * {@link AlertStore#findBySession} carries and for the same reason.
     */
    List<StoredNarrative> findBySession(SessionRef session);
}
