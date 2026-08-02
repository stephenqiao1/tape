package dev.tape.engine.port;

import dev.tape.engine.surveillance.Alert;
import java.util.Objects;

/**
 * An alert with the identity the store gave it.
 *
 * <p>Separate from {@link Alert} because the id is not part of the finding: two scans of the same
 * session produce the same alerts and different ids, and letting a database key into the value type
 * would make "same input, same alerts" false in a way that only shows up in an equality check.
 *
 * @param id the row's generated key, for a viewer to address one alert.
 * @param alert the finding itself.
 */
public record StoredAlert(long id, Alert alert) {

    public StoredAlert {
        Objects.requireNonNull(alert, "alert");
    }
}
