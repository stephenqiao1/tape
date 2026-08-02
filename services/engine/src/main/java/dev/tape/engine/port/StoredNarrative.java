package dev.tape.engine.port;

import dev.tape.engine.narrative.Narrative;
import java.util.Objects;

/**
 * A narrative and the alert it explains.
 *
 * <p>The alert is referenced by id rather than embedded, and that asymmetry is the architecture
 * showing through: a narrative belongs to an alert, an alert does not belong to a narrative. There
 * is no way to construct one of these that carries a changed alert, because it carries no alert at
 * all.
 *
 * @param alertId the row in {@code market.alerts} this text explains.
 * @param narrative the text, or the recorded reason there is none.
 */
public record StoredNarrative(long alertId, Narrative narrative) {

    public StoredNarrative {
        Objects.requireNonNull(narrative, "narrative");
        if (alertId < 1) {
            throw new IllegalArgumentException("alertId is a generated key, got: " + alertId);
        }
    }
}
