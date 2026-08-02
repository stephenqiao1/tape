package dev.tape.engine.api;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.narrative.CostSummary;
import dev.tape.engine.narrative.ModelSpec;
import dev.tape.engine.narrative.Narrative;
import dev.tape.engine.narrative.NarrativeConfig;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.StoredNarrative;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * What a session's narratives cost.
 *
 * <p>Computed on read from the stored telemetry rather than kept as a running total. The rows are
 * the source of truth -- each one carries the token counts a provider reported and the price they
 * were charged at -- and a cached aggregate would be a second number free to disagree with them.
 * A session is a few hundred rows, so the sum is not worth denormalising.
 */
@RestController
@RequestMapping("/api/narratives")
public final class NarrativeCostController {

    private final NarrativeStore narratives;
    private final NarrativeConfig config;

    public NarrativeCostController(NarrativeStore narratives, NarrativeConfig config) {
        this.narratives = narratives;
        this.config = config;
    }

    /**
     * The session's spend, its split by model, its latency distribution, and the counterfactual.
     *
     * <p>The counterfactual is priced against whichever model the complex tier is configured to
     * use, so changing that setting changes the comparison. That is right: the question is "what
     * would this have cost on the model we would otherwise have used", and which model that is is
     * a setting rather than a constant.
     */
    @GetMapping(path = "/{symbol}/{date}/cost", produces = MediaType.APPLICATION_JSON_VALUE)
    public CostSummaryView forSession(@PathVariable String symbol, @PathVariable String date) {
        LocalDate sessionDate = parse(date);
        List<StoredNarrative> stored = narratives.findBySession(new SessionRef(symbol, sessionDate));
        List<Narrative> all = stored.stream().map(StoredNarrative::narrative).toList();

        ModelSpec frontier = config.models().complex();
        return new CostSummaryView(
                symbol, sessionDate.toString(), frontier.provider(), frontier.modelId(), CostSummary.of(all, frontier));
    }

    /**
     * The summary, plus which model the counterfactual is priced against.
     *
     * <p>{@link CostSummary} is passed through rather than mirrored into a DTO, on the same
     * reasoning {@link AlertView} applies to {@code Evidence}: it is already a plain record of
     * integers, and restating it here would be a second description of the same arithmetic, free
     * to drift from the one that produced the numbers.
     *
     * @param frontierProvider the vendor the counterfactual prices against.
     * @param frontierModel the model the counterfactual prices against. The client needs it to
     *     label the comparison honestly -- "would have cost X on {@code claude-opus-5}" is a
     *     claim; "would have cost X" is a mystery.
     */
    public record CostSummaryView(
            String symbol, String sessionDate, String frontierProvider, String frontierModel, CostSummary summary) {}

    private static LocalDate parse(String date) {
        try {
            return LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "date must be ISO yyyy-mm-dd, got: " + date, e);
        }
    }
}
