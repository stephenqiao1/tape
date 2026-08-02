package dev.tape.engine.cli;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.service.SurveillanceScanner;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Runs the detectors over one stored session and writes the alerts.
 *
 * <p>Profile-gated for the same reason {@code LoadRunner} is: this replaces a session's alerts, and
 * a scan that fired because somebody started the web app is a surprise nobody wants.
 *
 * <pre>{@code
 * ./gradlew bootRun --args='--spring.profiles.active=scan \
 *   --tape.scan.symbol=AAPL --tape.scan.date=2012-06-21'
 * }</pre>
 *
 * <p>Reports the count by detector, because that number is the first sanity check on whether the
 * thresholds mean anything. Four thousand layering alerts on one ordinary day is not a finding, it
 * is a misconfigured rule.
 */
@Component
@Profile("scan")
public class ScanRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ScanRunner.class);

    /** Alerts printed per detector when summarising, so a scan does not fill a terminal. */
    private static final int SAMPLE_PER_TYPE = 3;

    private final SurveillanceScanner scanner;
    private final String symbol;
    private final LocalDate sessionDate;
    private final boolean dryRun;

    public ScanRunner(
            SurveillanceScanner scanner,
            @Value("${tape.scan.symbol}") String symbol,
            @Value("${tape.scan.date}") String sessionDate,
            @Value("${tape.scan.dry-run:false}") boolean dryRun) {
        this.scanner = scanner;
        this.symbol = symbol;
        this.sessionDate = LocalDate.parse(sessionDate);
        this.dryRun = dryRun;
    }

    @Override
    public void run(ApplicationArguments args) {
        SessionRef session = new SessionRef(symbol, sessionDate);
        long started = System.nanoTime();
        SurveillanceScanner.Result result = dryRun ? scanner.detect(session) : scanner.scan(session);
        long elapsed = System.nanoTime() - started;

        log.info(
                "scanned {} messages for {} in {}{}",
                result.messagesScanned(),
                session,
                Duration.ofNanos(elapsed),
                dryRun ? " (dry run, nothing written)" : "");

        Map<DetectorType, Integer> counts = result.countByType();
        log.info("--- alerts by detector: {} total ---", result.total());
        for (DetectorType type : DetectorType.values()) {
            log.info("  {} {}", pad(type.wireName()), counts.getOrDefault(type, 0));
            for (Alert alert : sample(result.alerts(), type)) {
                log.info(
                        "      seq {}-{}  {}  {}", alert.seqStart(), alert.seqEnd(), alert.severity(), alert.summary());
            }
        }
    }

    private static String pad(String name) {
        return name + " ".repeat(Math.max(1, 20 - name.length()));
    }

    private static List<Alert> sample(List<Alert> alerts, DetectorType type) {
        return alerts.stream()
                .filter(alert -> alert.type() == type)
                .limit(SAMPLE_PER_TYPE)
                .toList();
    }
}
