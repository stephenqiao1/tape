package dev.tape.engine.adapter;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.postgresql.util.PGobject;

/** Detector output in Postgres. */
public final class PostgresAlertStore implements AlertStore {

    /** Rows per batch execution. A session produces hundreds of alerts, not hundreds of thousands. */
    private static final int BATCH_ROWS = 500;

    private static final String DELETE_SQL = "DELETE FROM market.alerts WHERE symbol = ? AND session_date = ?";

    private static final String INSERT_SQL =
            """
            INSERT INTO market.alerts (
              symbol, session_date, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
              detector_type, severity, summary, payload
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""";

    private static final String SELECT_SQL =
            """
            SELECT id, seq_start, seq_end, timestamp_start_nanos, timestamp_end_nanos,
                   detector_type, severity, summary, payload
            FROM market.alerts
            WHERE symbol = ? AND session_date = ?
            ORDER BY timestamp_start_nanos, detector_type, id""";

    private final DataSource dataSource;
    private final AlertEvidenceCodec evidence = new AlertEvidenceCodec();

    public PostgresAlertStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void replaceSession(SessionRef session, List<Alert> alerts) {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                // Delete and insert in one transaction: a scan that failed halfway must not leave
                // a session with no alerts at all, which would read as "nothing was found".
                try (PreparedStatement delete = connection.prepareStatement(DELETE_SQL)) {
                    delete.setString(1, session.symbol());
                    delete.setObject(2, session.sessionDate());
                    delete.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement(INSERT_SQL)) {
                    int pending = 0;
                    for (Alert alert : alerts) {
                        bind(insert, session, alert);
                        insert.addBatch();
                        if (++pending == BATCH_ROWS) {
                            insert.executeBatch();
                            pending = 0;
                        }
                    }
                    if (pending > 0) {
                        insert.executeBatch();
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
            throw new StoreException("could not write alerts for " + session, e);
        }
    }

    private void bind(PreparedStatement statement, SessionRef session, Alert alert) throws SQLException {
        statement.setString(1, session.symbol());
        statement.setObject(2, session.sessionDate());
        statement.setLong(3, alert.seqStart());
        statement.setLong(4, alert.seqEnd());
        statement.setLong(5, alert.timestampStartNanos());
        statement.setLong(6, alert.timestampEndNanos());
        statement.setString(7, alert.type().wireName());
        statement.setString(8, alert.severity().name());
        statement.setString(9, alert.summary());
        statement.setObject(10, jsonb(evidence.encode(alert.evidence())));
    }

    private static PGobject jsonb(String json) throws SQLException {
        PGobject object = new PGobject();
        object.setType("jsonb");
        object.setValue(json);
        return object;
    }

    @Override
    public List<StoredAlert> findBySession(SessionRef session) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            try (ResultSet rows = statement.executeQuery()) {
                List<StoredAlert> alerts = new ArrayList<>();
                while (rows.next()) {
                    alerts.add(read(rows));
                }
                return alerts;
            }
        } catch (SQLException e) {
            throw new StoreException("could not read alerts for " + session, e);
        }
    }

    private StoredAlert read(ResultSet rows) throws SQLException {
        DetectorType type = DetectorType.ofWireName(rows.getString("detector_type"));
        Alert alert = new Alert(
                type,
                AlertSeverity.valueOf(rows.getString("severity")),
                rows.getLong("seq_start"),
                rows.getLong("seq_end"),
                rows.getLong("timestamp_start_nanos"),
                rows.getLong("timestamp_end_nanos"),
                rows.getString("summary"),
                evidence.decode(type, rows.getString("payload")));
        return new StoredAlert(rows.getLong("id"), alert);
    }

    @Override
    public long count(SessionRef session) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM market.alerts WHERE symbol = ? AND session_date = ?")) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new StoreException("could not count alerts for " + session, e);
        }
    }
}
