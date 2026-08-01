package dev.tape.engine.adapter;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;

/** Book images in Postgres. Small rows, read one at a time, on the hot path of every seek. */
public final class PostgresSnapshotStore implements SnapshotStore {

    private static final String INSERT_SQL =
            """
            INSERT INTO market.book_snapshots
              (symbol, session_date, seq, timestamp_nanos, format_version, resting_orders, image)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (symbol, session_date, seq) DO UPDATE
              SET timestamp_nanos = EXCLUDED.timestamp_nanos,
                  format_version  = EXCLUDED.format_version,
                  resting_orders  = EXCLUDED.resting_orders,
                  image           = EXCLUDED.image""";

    private static final String LATEST_SQL =
            """
            SELECT seq, timestamp_nanos, format_version, resting_orders, image
            FROM market.book_snapshots
            WHERE symbol = ? AND session_date = ? AND seq <= ?
            ORDER BY seq DESC
            LIMIT 1""";

    private final DataSource dataSource;

    public PostgresSnapshotStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void save(SessionRef session, StoredSnapshot snapshot) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            statement.setLong(3, snapshot.seq());
            statement.setLong(4, snapshot.timestampNanos());
            statement.setShort(5, snapshot.formatVersion());
            statement.setLong(6, snapshot.restingOrders());
            statement.setBytes(7, snapshot.image());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("saving snapshot at seq " + snapshot.seq() + " for " + session, e);
        }
    }

    @Override
    public Optional<StoredSnapshot> latestAtOrBefore(SessionRef session, long seq) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LATEST_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            statement.setLong(3, seq);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new StoredSnapshot(
                        rows.getLong("seq"),
                        rows.getLong("timestamp_nanos"),
                        rows.getShort("format_version"),
                        rows.getLong("resting_orders"),
                        rows.getBytes("image")));
            }
        } catch (SQLException e) {
            throw new StoreException("loading snapshot at or before seq " + seq + " for " + session, e);
        }
    }

    @Override
    public long count(SessionRef session) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM market.book_snapshots WHERE symbol = ? AND session_date = ?")) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        } catch (SQLException e) {
            throw new StoreException("counting snapshots for " + session, e);
        }
    }
}
