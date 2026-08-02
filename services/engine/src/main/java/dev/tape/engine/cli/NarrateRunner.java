package dev.tape.engine.cli;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.narrative.CostSummary;
import dev.tape.engine.narrative.NarrativeService;
import dev.tape.engine.narrative.NarrativeStatus;
import dev.tape.engine.port.StoredNarrative;
import dev.tape.engine.service.SessionNarrator;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Explains one session's alerts and attaches the text to them.
 *
 * <p>Profile-gated like {@code ScanRunner}, and for a stronger reason: this one spends money. A
 * narration that fired because somebody started the web app is a surprise that arrives on an
 * invoice.
 *
 * <pre>{@code
 * ./gradlew bootRun --args='--spring.profiles.active=narrate \
 *   --tape.narrate.symbol=AAPL --tape.narrate.date=2012-06-21'
 * }</pre>
 *
 * <p>{@code --tape.narrate.dry-run=true} runs everything -- routing, prompting, the calls, the
 * costing -- and writes nothing. Note that a dry run is not a free run: the calls are real. What it
 * skips is the database write, so it answers "what will this produce" rather than "what will this
 * cost".
 *
 * <p>Reports the counterfactual last, because that is the number the whole design is arguing for.
 */
@Component
@Profile("narrate")
public class NarrateRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(NarrateRunner.class);

    /** Narratives printed as a sample, so a run does not fill a terminal with prose. */
    private static final int SAMPLE = 3;

    private final SessionNarrator narrator;
    private final NarrativeService service;
    private final String symbol;
    private final LocalDate sessionDate;
    private final boolean dryRun;

    public NarrateRunner(
            SessionNarrator narrator,
            NarrativeService service,
            @Value("${tape.narrate.symbol}") String symbol,
            @Value("${tape.narrate.date}") String sessionDate,
            @Value("${tape.narrate.dry-run:false}") boolean dryRun) {
        this.narrator = narrator;
        this.service = service;
        this.symbol = symbol;
        this.sessionDate = LocalDate.parse(sessionDate);
        this.dryRun = dryRun;
    }

    @Override
    public void run(ApplicationArguments args) {
        SessionRef session = new SessionRef(symbol, sessionDate);
        log.info(
                "providers configured: {}",
                service.configuredProviders().isEmpty()
                        ? "none -- every narrative will be unavailable"
                        : service.configuredProviders());

        long started = System.nanoTime();
        SessionNarrator.Result result = dryRun ? narrator.describe(session) : narrator.narrate(session);
        long elapsed = System.nanoTime() - started;

        CostSummary cost = result.cost();
        log.info(
                "narrated {} alerts for {} in {}{}",
                cost.narratives(),
                session,
                Duration.ofNanos(elapsed),
                dryRun ? " (dry run, nothing written -- the calls were still made)" : "");
        log.info(
                "  generated {}   cached {}   unavailable {}   (cache hits {} of {} lookups)",
                cost.generated(),
                cost.cached(),
                cost.unavailable(),
                service.cache().hits(),
                service.cache().hits() + service.cache().misses());

        log.info("--- spend by model ---");
        for (CostSummary.ModelBreakdown model : cost.byModel()) {
            log.info(
                    "  {} {}/{}  {} narratives  {} in / {} out tokens  {}  ({} each)",
                    model.tier(),
                    model.provider(),
                    model.modelId(),
                    model.narratives(),
                    model.inputTokens(),
                    model.outputTokens(),
                    dollars(model.spentMicros()),
                    dollars(model.meanCostMicros()));
        }

        CostSummary.LatencyDistribution latency = cost.latency();
        log.info(
                "--- latency over {} calls: p50 {} ms, p90 {} ms, p99 {} ms, max {} ms ---",
                latency.samples(),
                latency.p50Millis(),
                latency.p90Millis(),
                latency.p99Millis(),
                latency.maxMillis());

        log.info("--- what it cost ---");
        log.info("  actually spent                    {}", dollars(cost.spentMicros()));
        log.info("  every alert on the frontier model {}", dollars(cost.frontierOnlyMicros()));
        log.info("  saved by routing                  {}", dollars(cost.routerSavedMicros()));
        log.info("  avoided by the cache              {}", dollars(cost.cacheSavedMicros()));

        for (StoredNarrative sample : result.narratives().stream().limit(SAMPLE).toList()) {
            log.info(
                    "  alert {} [{}] {}",
                    sample.alertId(),
                    sample.narrative().status(),
                    sample.narrative().status() == NarrativeStatus.UNAVAILABLE
                            ? sample.narrative().detail()
                            : sample.narrative().text());
        }
    }

    /** Micros as a currency amount. Integer arithmetic: the fraction is formatted, never divided. */
    private static String dollars(long micros) {
        String sign = micros < 0 ? "-" : "";
        long magnitude = Math.abs(micros);
        return String.format(Locale.ROOT, "%s$%d.%06d", sign, magnitude / 1_000_000L, magnitude % 1_000_000L);
    }
}
