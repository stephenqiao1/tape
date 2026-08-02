package dev.tape.engine.api;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.port.StoredNarrative;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The alerts a batch scan found for a session.
 *
 * <p>Read-only and whole-session. The viewer needs every alert at once -- they become markers along
 * a scrub bar, which is a picture of the entire day -- so there is no paging here and no filtering:
 * a session's alerts are a few hundred rows, and a client that received a filtered subset could not
 * draw the bar.
 *
 * <p>These come from the batch scan rather than from the live replay on purpose. Only a scan that
 * started at the open has seen the whole session; a replay that a user seeked into has detectors
 * with no history, and its markers would depend on where they happened to jump.
 */
@RestController
@RequestMapping("/api/alerts")
public final class AlertController {

    private final AlertStore alerts;
    private final NarrativeStore narratives;

    public AlertController(AlertStore alerts, NarrativeStore narratives) {
        this.alerts = alerts;
        this.narratives = narratives;
    }

    /**
     * Every alert for a session, each with its narrative if one has been generated.
     *
     * <p>Two queries joined here rather than one query over both, and that is the layering being
     * honest rather than a missed optimisation: alerts are a detector's output and narratives are
     * an optional annotation on them, so the narrative half can fail, be absent, or be dropped
     * entirely without the alert half noticing. A session is a few hundred rows; the second round
     * trip costs nothing worth the coupling.
     */
    @GetMapping(path = "/{symbol}/{date}", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<AlertView> forSession(@PathVariable String symbol, @PathVariable String date) {
        SessionRef session = new SessionRef(symbol, parse(date));
        List<StoredAlert> stored = alerts.findBySession(session);

        Map<Long, NarrativeView> byAlert = new HashMap<>();
        for (StoredNarrative narrative : narratives.findBySession(session)) {
            byAlert.put(narrative.alertId(), NarrativeView.of(narrative.narrative()));
        }
        return stored.stream()
                .map(alert -> AlertView.of(alert, byAlert.get(alert.id())))
                .toList();
    }

    private static LocalDate parse(String date) {
        try {
            return LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "date must be ISO yyyy-mm-dd, got: " + date, e);
        }
    }
}
