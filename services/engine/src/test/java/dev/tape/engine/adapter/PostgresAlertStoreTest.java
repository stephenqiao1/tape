package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.Evidence;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Alerts through a real database, including the {@code jsonb} evidence round trip.
 *
 * <p>Against the same TimescaleDB image the compose file runs, per {@code AGENTS.md} §2 -- the
 * payload column is {@code jsonb}, which H2 does not have, so testing against anything else would
 * assert that a fiction works.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresAlertStoreTest {

    private static final SessionRef SESSION = new SessionRef("AAPL", LocalDate.of(2012, 6, 21));

    private AlertStore alerts;

    @BeforeAll
    void migrate() {
        DataSource dataSource = TimescaleContainer.freshDatabase("postgresalertstoretest");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        alerts = new PostgresAlertStore(dataSource);
    }

    private static Alert layering(long seqStart, long seqEnd) {
        return new Alert(
                DetectorType.LAYERING,
                AlertSeverity.WARNING,
                seqStart,
                seqEnd,
                34_200_000_000_000L + seqStart,
                34_200_000_000_000L + seqEnd,
                "4 bid orders at worsening prices, 3 of 4 withdrawn",
                new Evidence.Layering(
                        Side.BUY,
                        List.of(new Evidence.LayeredOrder(101L, 5_849_800L, 100, seqStart, seqEnd)),
                        seqEnd,
                        5_850_000L,
                        180,
                        3,
                        0.75,
                        300_000_000L));
    }

    private static Alert spoofing(long seq) {
        return new Alert(
                DetectorType.SPOOFING,
                AlertSeverity.CRITICAL,
                seq,
                seq + 5,
                34_300_000_000_000L,
                34_300_200_000_000L,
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

    @Test
    void roundTripsAnAlertThroughTheDatabase() {
        alerts.replaceSession(SESSION, List.of(layering(10, 20)));

        List<StoredAlert> read = alerts.findBySession(SESSION);

        assertThat(read).hasSize(1);
        Alert alert = read.get(0).alert();
        assertThat(alert.type()).isEqualTo(DetectorType.LAYERING);
        assertThat(alert.severity()).isEqualTo(AlertSeverity.WARNING);
        assertThat(alert.seqStart()).isEqualTo(10);
        assertThat(alert.seqEnd()).isEqualTo(20);
        assertThat(alert.summary()).isEqualTo("4 bid orders at worsening prices, 3 of 4 withdrawn");
        assertThat(read.get(0).id()).isPositive();
    }

    @Test
    void keepsTheEvidencePayloadFieldForField() {
        // The payload is what makes an alert reviewable; a round trip that lost a number would
        // leave a finding nobody could recompute.
        alerts.replaceSession(SESSION, List.of(spoofing(500)));

        Evidence evidence = alerts.findBySession(SESSION).get(0).alert().evidence();

        assertThat(evidence).isInstanceOf(Evidence.Spoofing.class);
        Evidence.Spoofing spoof = (Evidence.Spoofing) evidence;
        assertThat(spoof.orderId()).isEqualTo(77L);
        assertThat(spoof.side()).isEqualTo(Side.SELL);
        assertThat(spoof.shares()).isEqualTo(1_200);
        assertThat(spoof.levelSharesBefore()).isEqualTo(400L);
        assertThat(spoof.sizeMultiple()).isEqualTo(3.0);
        assertThat(spoof.lifetimeNanos()).isEqualTo(185_000_000L);
        assertThat(spoof.midMoveHalfTicks()).isEqualTo(400L);
    }

    @Test
    void replacesRatherThanAppendsSoARescanIsIdempotent() {
        // Detection is deterministic, so scanning a session twice must leave the table as one scan
        // would -- not with two copies of every finding.
        alerts.replaceSession(SESSION, List.of(layering(10, 20), spoofing(500)));
        alerts.replaceSession(SESSION, List.of(layering(10, 20), spoofing(500)));

        assertThat(alerts.count(SESSION)).isEqualTo(2L);
    }

    @Test
    void clearsASessionWhenAScanFindsNothing() {
        alerts.replaceSession(SESSION, List.of(layering(10, 20)));

        alerts.replaceSession(SESSION, List.of());

        assertThat(alerts.findBySession(SESSION)).isEmpty();
    }

    @Test
    void keepsSessionsApart() {
        SessionRef other = new SessionRef("MSFT", LocalDate.of(2012, 6, 21));
        alerts.replaceSession(SESSION, List.of(layering(10, 20)));
        alerts.replaceSession(other, List.of(spoofing(900)));

        alerts.replaceSession(SESSION, List.of());

        assertThat(alerts.count(other)).isEqualTo(1L);
    }

    @Test
    void ordersByWhereEachPatternBegan() {
        // The viewer lists and seeks by the start of a pattern, so that is the order it gets.
        alerts.replaceSession(SESSION, List.of(spoofing(500), layering(10, 20)));

        assertThat(alerts.findBySession(SESSION))
                .extracting(stored -> stored.alert().timestampStartNanos())
                .containsExactly(34_200_000_000_010L, 34_300_000_000_000L);
    }
}
