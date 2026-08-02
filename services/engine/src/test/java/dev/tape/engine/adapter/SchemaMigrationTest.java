package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The migrations, run against the TimescaleDB image the compose file uses.
 *
 * <p>Not H2, per {@code AGENTS.md}: hypertables, compression policies and {@code jsonb} do not
 * exist there, so a green H2 run would prove only that H2 ignores what it does not understand.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaMigrationTest {

    private static final List<String> UNDO_IN_ORDER = List.of(
            "db/undo/U6__narrative_telemetry.sql",
            "db/undo/U5__alert_spans.sql",
            "db/undo/U4__create_alerts.sql",
            "db/undo/U3__create_book_snapshots.sql",
            "db/undo/U2__create_messages_hypertable.sql",
            "db/undo/U1__bootstrap_schema.sql");

    private DataSource dataSource;

    @BeforeAll
    void migrate() {
        dataSource = TimescaleContainer.freshDatabase("schemamigrationtest");
        flyway().migrate();
    }

    private Flyway flyway() {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load();
    }

    // --- forward ------------------------------------------------------------------

    @Test
    void appliesEveryMigrationInOrder() {
        assertThat(query("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
                .containsExactly("1", "2", "3", "4", "5", "6");
    }

    @Test
    void messagesIsAHypertablePartitionedOnTimestampNanos() {
        assertThat(
                        query(
                                """
                        SELECT d.column_name
                        FROM timescaledb_information.dimensions d
                        WHERE d.hypertable_schema = 'market' AND d.hypertable_name = 'messages'
                        """))
                .containsExactly("timestamp_nanos");
    }

    @Test
    void messagesHasACompressionPolicy() {
        assertThat(
                        query(
                                """
                        SELECT proc_name FROM timescaledb_information.jobs
                        WHERE hypertable_schema = 'market' AND hypertable_name = 'messages'
                        """))
                .contains("policy_compression");
    }

    @Test
    void messagesCarriesEveryMarketMessageFieldPlusSessionAndWindowEdge() {
        assertThat(
                        query(
                                """
                        SELECT column_name FROM information_schema.columns
                        WHERE table_schema = 'market' AND table_name = 'messages'
                        ORDER BY column_name
                        """))
                .containsExactlyInAnyOrder(
                        "symbol",
                        "session_date",
                        "seq",
                        "timestamp_nanos",
                        "event_type",
                        "order_id",
                        "shares",
                        "price_ticks",
                        "side",
                        "edge_ask_price_ticks",
                        "edge_ask_shares",
                        "edge_bid_price_ticks",
                        "edge_bid_shares");
    }

    @Test
    void bookSnapshotsIsKeyedBySymbolSessionAndSeq() {
        assertThat(
                        query(
                                """
                        SELECT a.attname
                        FROM pg_index i
                        JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY (i.indkey)
                        WHERE i.indrelid = 'market.book_snapshots'::regclass AND i.indisprimary
                        ORDER BY a.attname
                        """))
                .containsExactly("seq", "session_date", "symbol");
    }

    @Test
    void alertsStoresPayloadAsJsonbAndAllowsNullNarrative() {
        assertThat(
                        query(
                                """
                        SELECT data_type FROM information_schema.columns
                        WHERE table_schema = 'market' AND table_name = 'alerts' AND column_name = 'payload'
                        """))
                .containsExactly("jsonb");
        assertThat(
                        query(
                                """
                        SELECT column_name FROM information_schema.columns
                        WHERE table_schema = 'market' AND table_name = 'alerts' AND is_nullable = 'YES'
                        ORDER BY column_name
                        """))
                .containsExactlyInAnyOrder(
                        "narrative",
                        "narrative_billed",
                        "narrative_cost_micros",
                        "narrative_detail",
                        "narrative_evidence_hash",
                        "narrative_input_tokens",
                        "narrative_latency_millis",
                        "narrative_model",
                        "narrative_output_tokens",
                        "narrative_provider",
                        "narrative_status",
                        "narrative_tier");
    }

    /**
     * The same invariant {@code Narrative} enforces in Java, checked in the table.
     *
     * <p>Stated twice on purpose: a table that can only be written by one application today is a
     * table that will be written by two eventually, and "cached narratives are not billed" is the
     * assumption every number on the cost dashboard rests on.
     */
    @Test
    void alertsRejectsACachedNarrativeMarkedAsBilled() {
        assertThatThrownBy(
                        () -> execute(
                                """
                        INSERT INTO market.alerts
                          (symbol, session_date, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
                           detector_type, severity, summary, payload,
                           narrative, narrative_model, narrative_provider, narrative_tier, narrative_status,
                           narrative_input_tokens, narrative_output_tokens, narrative_cost_micros, narrative_billed)
                        VALUES ('AAPL', DATE '2012-06-21', 9, 9, 9, 9, 'spoofing', 'high', 'a summary', '{}'::jsonb,
                                'reused text', 'a-model', 'a-vendor', 'SIMPLE', 'CACHED', 10, 20, 5, true)
                        """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("alerts_narrative_billed_matches_status");
    }

    @Test
    void alertsRejectsANarrativeWithNoTokenCountsBehindItsCost() {
        assertThatThrownBy(
                        () -> execute(
                                """
                        INSERT INTO market.alerts
                          (symbol, session_date, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
                           detector_type, severity, summary, payload,
                           narrative, narrative_model, narrative_provider, narrative_tier, narrative_status,
                           narrative_cost_micros, narrative_billed)
                        VALUES ('AAPL', DATE '2012-06-21', 10, 10, 10, 10, 'spoofing', 'high', 's', '{}'::jsonb,
                                'text with a price nobody can check', 'a-model', 'a-vendor', 'SIMPLE', 'GENERATED',
                                5, true)
                        """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("alerts_narrative_has_provenance");
    }

    @Test
    void alertsRejectsANarrativeWithoutItsProvenance() {
        execute(
                """
                INSERT INTO market.alerts
                  (symbol, session_date, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
                   detector_type, severity, summary, payload)
                VALUES ('AAPL', DATE '2012-06-21', 1, 1, 1, 1, 'spoofing', 'high', 'a summary', '{"a":1}'::jsonb)
                """);

        assertThatThrownBy(
                        () -> execute(
                                """
                        INSERT INTO market.alerts
                          (symbol, session_date, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
                           detector_type, severity, summary, payload, narrative)
                        VALUES ('AAPL', DATE '2012-06-21', 2, 2, 2, 2, 'spoofing', 'high', 'a summary',
                                '{}'::jsonb, 'because reasons')
                        """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("alerts_narrative_has_provenance");
    }

    @Test
    void messagesRejectsAnUnknownEventTypeAndAnUnknownSide() {
        assertThatThrownBy(() -> insertMessage(8, 1)).hasMessageContaining("messages_event_type_known");
        assertThatThrownBy(() -> insertMessage(1, 0)).hasMessageContaining("messages_side_known");
    }

    // --- reversibility ---------------------------------------------------------------

    /**
     * Flyway Community has no {@code undo}; that is a Teams feature. So each migration ships a
     * hand-written counterpart under {@code db/undo}, and "reversible" means this test ran them and
     * got an empty database back -- not that someone believed the SQL looked symmetric.
     */
    @Test
    void everyMigrationCanBeUndoneBackToAnEmptyDatabase() {
        DataSource scratch = TimescaleContainer.freshDatabase("schemarollbacktest");
        Flyway forward = Flyway.configure()
                .dataSource(scratch)
                .locations("classpath:db/migration")
                .load();

        forward.migrate();
        assertThat(tablesIn(scratch, "market")).isNotEmpty();

        for (String script : UNDO_IN_ORDER) {
            executeOn(scratch, readResource(script));
        }

        assertThat(schemaExists(scratch, "market"))
                .as("undo scripts must leave no trace of the market schema")
                .isFalse();
        assertThat(extensionExists(scratch, "timescaledb")).isFalse();
    }

    @Test
    void theSchemaCanBeRebuiltAfterBeingUndone() {
        DataSource scratch = TimescaleContainer.freshDatabase("schemarebuildtest");
        Flyway forward = Flyway.configure()
                .dataSource(scratch)
                .locations("classpath:db/migration")
                .load();

        forward.migrate();
        for (String script : UNDO_IN_ORDER) {
            executeOn(scratch, readResource(script));
        }
        executeOn(scratch, "DROP TABLE flyway_schema_history");

        // A session that has dropped the timescaledb extension cannot create it again;
        // TimescaleDB requires a new backend. Reconnect rather than gamble on which
        // pooled connection Flyway picks up.
        DataSource reconnected = TimescaleContainer.connectTo("schemarebuildtest");
        Flyway.configure()
                .dataSource(reconnected)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        assertThat(tablesIn(reconnected, "market")).contains("messages", "book_snapshots", "alerts");
    }

    // --- plumbing ----------------------------------------------------------------------

    private void insertMessage(int eventType, int side) {
        execute(
                """
                INSERT INTO market.messages
                  (symbol, session_date, seq, timestamp_nanos, event_type, order_id, shares, price_ticks, side)
                VALUES ('AAPL', DATE '2012-06-21', 1, 1, %d, 1, 1, 1, %d)
                """
                        .formatted(eventType, side));
    }

    private List<String> query(String sql) {
        return queryOn(dataSource, sql);
    }

    private static List<String> queryOn(DataSource source, String sql) {
        List<String> values = new ArrayList<>();
        try (Connection connection = source.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("query failed: " + sql, e);
        }
        return values;
    }

    private void execute(String sql) {
        executeOn(dataSource, sql);
    }

    private static void executeOn(DataSource source, String sql) {
        try (Connection connection = source.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            // Wrapped, not swallowed: the constraint name in the cause is what the
            // assertions match on.
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static List<String> tablesIn(DataSource source, String schema) {
        return queryOn(
                source, "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + schema + "'");
    }

    private static boolean schemaExists(DataSource source, String schema) {
        return !queryOn(
                        source,
                        "SELECT schema_name FROM information_schema.schemata WHERE schema_name = '" + schema + "'")
                .isEmpty();
    }

    private static boolean extensionExists(DataSource source, String extension) {
        return !queryOn(source, "SELECT extname FROM pg_extension WHERE extname = '" + extension + "'")
                .isEmpty();
    }

    private static String readResource(String path) {
        try (InputStream in = SchemaMigrationTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing resource: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("could not read " + path, e);
        }
    }
}
