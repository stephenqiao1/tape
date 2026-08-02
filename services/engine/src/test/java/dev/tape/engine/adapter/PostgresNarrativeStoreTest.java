package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.narrative.ModelSpec;
import dev.tape.engine.narrative.ModelTier;
import dev.tape.engine.narrative.Narrative;
import dev.tape.engine.narrative.NarrativeCost;
import dev.tape.engine.narrative.NarrativeStatus;
import dev.tape.engine.narrative.RoutingDecision;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.port.StoredNarrative;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.Evidence;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Narratives and their telemetry through a real database.
 *
 * <p>Against the TimescaleDB image the compose file runs, per {@code AGENTS.md} §2. The check
 * constraints V6 adds are the reason: they are the last line of defence on the cost numbers, and
 * a database that ignores them would let this test assert that a fiction holds.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresNarrativeStoreTest {

    private static final SessionRef SESSION = new SessionRef("AAPL", LocalDate.of(2012, 6, 21));
    private static final SessionRef OTHER_SESSION = new SessionRef("MSFT", LocalDate.of(2012, 6, 21));

    private static final ModelSpec CHEAP =
            new ModelSpec("anthropic", "claude-haiku-4-5", 1_000_000L, 5_000_000L, 400, "");

    private AlertStore alerts;
    private NarrativeStore narratives;

    @BeforeAll
    void migrate() {
        DataSource dataSource = TimescaleContainer.freshDatabase("postgresnarrativestoretest");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        alerts = new PostgresAlertStore(dataSource);
        narratives = new PostgresNarrativeStore(dataSource);
    }

    @BeforeEach
    void seedAlerts() {
        alerts.replaceSession(SESSION, List.of(spoofing(100), spoofing(200)));
        alerts.replaceSession(OTHER_SESSION, List.of(spoofing(300)));
    }

    private static Alert spoofing(long seq) {
        return new Alert(
                DetectorType.SPOOFING,
                AlertSeverity.CRITICAL,
                seq,
                seq + 5,
                34_300_000_000_000L + seq,
                34_300_200_000_000L + seq,
                "1200 shares pulled after 185 ms",
                new Evidence.Spoofing(
                        77L,
                        Side.SELL,
                        5_860_000L,
                        1_200,
                        400L,
                        3.0,
                        100L,
                        185_000_000L,
                        11_710_000L,
                        11_710_400L,
                        400L));
    }

    private static Narrative generated(long inputTokens, long outputTokens, long latencyMillis) {
        return Narrative.generated(
                "1,200 shares were posted at 586.0000 and cancelled 185 ms later.",
                "a-digest",
                new NarrativeCost(
                        CHEAP.provider(),
                        CHEAP.modelId(),
                        ModelTier.SIMPLE,
                        inputTokens,
                        outputTokens,
                        latencyMillis,
                        CHEAP.costMicros(inputTokens, outputTokens),
                        true));
    }

    private static Narrative unavailable(String detail) {
        return Narrative.unavailable(
                "a-digest", new RoutingDecision(ModelTier.SIMPLE, CHEAP, "one detector, short span"), detail);
    }

    // --- round trips ------------------------------------------------------------------

    @Test
    void roundTripsAGeneratedNarrativeWithEveryTelemetryField() {
        long alertId = alerts.findBySession(SESSION).get(0).id();
        Narrative narrative = generated(1_000L, 100L, 250L);

        narratives.attachAll(SESSION, List.of(new StoredNarrative(alertId, narrative)));

        List<StoredNarrative> read = narratives.findBySession(SESSION);
        assertThat(read).hasSize(1);
        assertThat(read.get(0).alertId()).isEqualTo(alertId);
        assertThat(read.get(0).narrative()).isEqualTo(narrative);
        // The cost the tokens imply, not a number the writer chose: 1000 * $1 + 100 * $5 per MTok.
        assertThat(read.get(0).narrative().cost().costMicros()).isEqualTo(1_500L);
    }

    /**
     * The degraded path survives a round trip too.
     *
     * <p>"No narrative, and here is why" is a state the viewer renders, so it has to be a state the
     * database can hold -- distinct from a row nothing has looked at, which stays NULL.
     */
    @Test
    void roundTripsAnUnavailableNarrativeWithItsReason() {
        long alertId = alerts.findBySession(SESSION).get(0).id();
        Narrative narrative = unavailable("no client is configured for provider 'anthropic'");

        narratives.attachAll(SESSION, List.of(new StoredNarrative(alertId, narrative)));

        StoredNarrative read = narratives.findBySession(SESSION).get(0);
        assertThat(read.narrative().status()).isEqualTo(NarrativeStatus.UNAVAILABLE);
        assertThat(read.narrative().text()).isEmpty();
        assertThat(read.narrative().detail()).contains("no client is configured");
        assertThat(read.narrative().cost().billed()).isFalse();
        assertThat(read.narrative().cost().costMicros()).isZero();
    }

    @Test
    void roundTripsACacheHitAsUnbilledWhileKeepingWhatItWouldHaveCost() {
        long alertId = alerts.findBySession(SESSION).get(0).id();
        Narrative reused = generated(1_000L, 100L, 250L).asCacheHit();

        narratives.attachAll(SESSION, List.of(new StoredNarrative(alertId, reused)));

        StoredNarrative read = narratives.findBySession(SESSION).get(0);
        assertThat(read.narrative().status()).isEqualTo(NarrativeStatus.CACHED);
        assertThat(read.narrative().cost().billed()).isFalse();
        assertThat(read.narrative().cost().costMicros()).isEqualTo(1_500L);
        assertThat(read.narrative().cost().latencyMillis()).isZero();
    }

    // --- what it will not do ----------------------------------------------------------

    @Test
    void returnsNothingForAlertsNoNarrationRunHasLookedAt() {
        assertThat(narratives.findBySession(SESSION)).isEmpty();
    }

    /**
     * An alert id from another session updates nothing, and that failure surfaces.
     *
     * <p>Silently writing nothing would mean a narrative was generated -- and paid for -- against
     * a finding it was never attached to, which is the mis-attribution the session scoping exists
     * to prevent.
     */
    @Test
    void refusesToAttachToAnAlertFromAnotherSession() {
        long foreignId = alerts.findBySession(OTHER_SESSION).get(0).id();

        assertThatThrownBy(() ->
                        narratives.attachAll(SESSION, List.of(new StoredNarrative(foreignId, generated(1L, 1L, 1L)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not in AAPL@2012-06-21");

        assertThat(narratives.findBySession(OTHER_SESSION)).isEmpty();
    }

    /**
     * Narration only annotates. Re-running a scan drops the alerts and their narratives with them,
     * which is correct: an explanation of evidence that no longer exists is worse than none.
     */
    @Test
    void loosesNarrativesWhenTheAlertsBeneathThemAreRescanned() {
        long alertId = alerts.findBySession(SESSION).get(0).id();
        narratives.attachAll(SESSION, List.of(new StoredNarrative(alertId, generated(1_000L, 100L, 250L))));
        assertThat(narratives.findBySession(SESSION)).hasSize(1);

        alerts.replaceSession(SESSION, List.of(spoofing(100), spoofing(200)));

        assertThat(narratives.findBySession(SESSION)).isEmpty();
    }

    @Test
    void attachesEveryNarrativeInOneTransactionOrNone() {
        List<StoredAlert> stored = alerts.findBySession(SESSION);
        long good = stored.get(0).id();
        long foreign = alerts.findBySession(OTHER_SESSION).get(0).id();

        assertThatThrownBy(() -> narratives.attachAll(
                        SESSION,
                        List.of(
                                new StoredNarrative(good, generated(1_000L, 100L, 250L)),
                                new StoredNarrative(foreign, generated(1_000L, 100L, 250L)))))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(narratives.findBySession(SESSION))
                .as("the good half must not survive a batch that failed")
                .isEmpty();
    }

    @Test
    void writesNothingForAnEmptyRun() {
        narratives.attachAll(SESSION, List.of());

        assertThat(narratives.findBySession(SESSION)).isEmpty();
    }
}
