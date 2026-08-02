package dev.tape.engine.adapter;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.narrative.ModelTier;
import dev.tape.engine.narrative.Narrative;
import dev.tape.engine.narrative.NarrativeCost;
import dev.tape.engine.narrative.NarrativeStatus;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.StoredNarrative;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/** Narratives and their cost, in the alert rows they explain. */
public final class PostgresNarrativeStore implements NarrativeStore {

    /** Rows per batch execution. A session narrates hundreds of alerts, not hundreds of thousands. */
    private static final int BATCH_ROWS = 500;

    /**
     * Scoped by symbol and date as well as by id.
     *
     * <p>The id alone would be enough to find the row. The extra predicate is what makes a
     * mismatched id update nothing instead of updating some other session's alert -- and the
     * update count is checked, so "nothing" surfaces as a failure rather than as a narrative that
     * silently went nowhere.
     */
    private static final String UPDATE_SQL =
            """
            UPDATE market.alerts SET
              narrative = ?, narrative_detail = ?, narrative_status = ?,
              narrative_model = ?, narrative_provider = ?, narrative_tier = ?,
              narrative_evidence_hash = ?, narrative_input_tokens = ?, narrative_output_tokens = ?,
              narrative_latency_millis = ?, narrative_cost_micros = ?, narrative_billed = ?
            WHERE id = ? AND symbol = ? AND session_date = ?""";

    private static final String SELECT_SQL =
            """
            SELECT id, narrative, narrative_detail, narrative_status,
                   narrative_model, narrative_provider, narrative_tier,
                   narrative_evidence_hash, narrative_input_tokens, narrative_output_tokens,
                   narrative_latency_millis, narrative_cost_micros, narrative_billed
            FROM market.alerts
            WHERE symbol = ? AND session_date = ? AND narrative_status IS NOT NULL
            ORDER BY id""";

    private final DataSource dataSource;

    public PostgresNarrativeStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void attachAll(SessionRef session, List<StoredNarrative> narratives) {
        if (narratives.isEmpty()) {
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement update = connection.prepareStatement(UPDATE_SQL)) {
                    int pending = 0;
                    List<StoredNarrative> batched = new ArrayList<>(BATCH_ROWS);
                    for (StoredNarrative narrative : narratives) {
                        bind(update, session, narrative);
                        update.addBatch();
                        batched.add(narrative);
                        if (++pending == BATCH_ROWS) {
                            checkAllMatched(update.executeBatch(), batched, session);
                            batched.clear();
                            pending = 0;
                        }
                    }
                    if (pending > 0) {
                        checkAllMatched(update.executeBatch(), batched, session);
                    }
                }
                connection.commit();
            } catch (RuntimeException | SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new StoreException("could not attach narratives for " + session, e);
        }
    }

    /**
     * Every update must have hit exactly one row.
     *
     * <p>Zero means the alert id does not belong to this session, which means a narrative was
     * generated -- and paid for -- against the wrong finding. That is exactly the kind of silent
     * mis-attribution the session scoping exists to prevent, so it fails the batch rather than
     * being counted as a successful write of nothing.
     */
    private static void checkAllMatched(int[] counts, List<StoredNarrative> batch, SessionRef session) {
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 0) {
                throw new IllegalArgumentException(
                        "alert " + batch.get(i).alertId() + " is not in " + session + "; nothing was attached");
            }
        }
    }

    private void bind(PreparedStatement statement, SessionRef session, StoredNarrative stored) throws SQLException {
        Narrative narrative = stored.narrative();
        NarrativeCost cost = narrative.cost();
        boolean generated = narrative.status() != NarrativeStatus.UNAVAILABLE;

        setNullableString(statement, 1, generated ? narrative.text() : null);
        setNullableString(statement, 2, narrative.detail().isEmpty() ? null : narrative.detail());
        statement.setString(3, narrative.status().name());
        // The vendor-facing provenance columns stay NULL when nothing was called, so the V6 check
        // constraint reads as "text implies provenance" rather than "we wrote a model name anyway".
        setNullableString(statement, 4, generated ? cost.modelId() : null);
        setNullableString(statement, 5, generated ? cost.provider() : null);
        statement.setString(6, cost.tier().name());
        setNullableString(statement, 7, narrative.evidenceHash());
        statement.setLong(8, cost.inputTokens());
        statement.setLong(9, cost.outputTokens());
        statement.setLong(10, cost.latencyMillis());
        statement.setLong(11, cost.costMicros());
        statement.setBoolean(12, cost.billed());
        statement.setLong(13, stored.alertId());
        statement.setString(14, session.symbol());
        statement.setObject(15, session.sessionDate());
    }

    private static void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    @Override
    public List<StoredNarrative> findBySession(SessionRef session) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            try (ResultSet rows = statement.executeQuery()) {
                List<StoredNarrative> found = new ArrayList<>();
                while (rows.next()) {
                    found.add(read(rows));
                }
                return found;
            }
        } catch (SQLException e) {
            throw new StoreException("could not read narratives for " + session, e);
        }
    }

    private static StoredNarrative read(ResultSet rows) throws SQLException {
        NarrativeStatus status = NarrativeStatus.valueOf(rows.getString("narrative_status"));
        NarrativeCost cost = new NarrativeCost(
                orEmpty(rows.getString("narrative_provider")),
                orEmpty(rows.getString("narrative_model")),
                ModelTier.valueOf(rows.getString("narrative_tier")),
                rows.getLong("narrative_input_tokens"),
                rows.getLong("narrative_output_tokens"),
                rows.getLong("narrative_latency_millis"),
                rows.getLong("narrative_cost_micros"),
                rows.getBoolean("narrative_billed"));
        Narrative narrative = new Narrative(
                status,
                orEmpty(rows.getString("narrative")),
                orEmpty(rows.getString("narrative_detail")),
                orEmpty(rows.getString("narrative_evidence_hash")),
                cost);
        return new StoredNarrative(rows.getLong("id"), narrative);
    }

    /**
     * A NULL column becomes an empty string.
     *
     * <p>{@link Narrative} models "no text" as empty rather than null, so the round trip has to
     * agree with it -- a null slipping through would be a narrative that fails its own invariant
     * on the way back out of the database.
     */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
