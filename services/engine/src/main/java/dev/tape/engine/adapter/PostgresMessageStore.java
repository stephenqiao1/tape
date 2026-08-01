package dev.tape.engine.adapter;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.model.WindowEdge;
import dev.tape.engine.port.MessageStore;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;

/**
 * Messages in TimescaleDB.
 *
 * <p>Ingest goes through {@code COPY}, not {@code INSERT}. A session is 400k rows; row-by-row
 * inserts pay per-statement parse, plan and round-trip costs on every one of them, and batching
 * only softens that. {@code COPY} streams a single command and is roughly an order of magnitude
 * faster -- the difference between loading a day in seconds and in minutes.
 */
public final class PostgresMessageStore implements MessageStore {

    /** Rows buffered before a flush to the COPY stream. Bounded, so memory does not track file size. */
    private static final int COPY_BATCH_ROWS = 4096;

    private static final String COPY_SQL =
            """
            COPY market.messages (
              symbol, session_date, seq, timestamp_nanos, event_type, order_id, shares, price_ticks, side,
              edge_ask_price_ticks, edge_ask_shares, edge_bid_price_ticks, edge_bid_shares
            ) FROM STDIN""";

    private static final String RANGE_SQL =
            """
            SELECT seq, timestamp_nanos, event_type, order_id, shares, price_ticks, side,
                   edge_ask_price_ticks, edge_ask_shares, edge_bid_price_ticks, edge_bid_shares
            FROM market.messages
            WHERE symbol = ? AND session_date = ? AND seq > ? AND seq <= ?
            ORDER BY seq""";

    private static final String LAST_SEQ_SQL =
            """
            SELECT seq FROM market.messages
            WHERE symbol = ? AND session_date = ? AND timestamp_nanos <= ?
            ORDER BY timestamp_nanos DESC, seq DESC
            LIMIT 1""";

    private final DataSource dataSource;

    public PostgresMessageStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public long ingest(SessionRef session, Iterator<SessionMessage> messages) {
        try (Connection connection = dataSource.getConnection()) {
            CopyIn copy = connection.unwrap(PGConnection.class).getCopyAPI().copyIn(COPY_SQL);
            long rows = 0;
            try {
                StringBuilder batch = new StringBuilder(1 << 16);
                int buffered = 0;
                while (messages.hasNext()) {
                    appendRow(batch, session, messages.next());
                    rows++;
                    if (++buffered == COPY_BATCH_ROWS) {
                        flush(copy, batch);
                        buffered = 0;
                    }
                }
                flush(copy, batch);
                copy.endCopy();
            } catch (RuntimeException | SQLException e) {
                // Cancel rather than leave the connection stuck mid-COPY. The original
                // failure is what propagates; a cancel failure rides along as suppressed.
                try {
                    if (copy.isActive()) {
                        copy.cancelCopy();
                    }
                } catch (SQLException cancelFailure) {
                    e.addSuppressed(cancelFailure);
                }
                throw e;
            }
            return rows;
        } catch (SQLException e) {
            throw new StoreException("COPY into market.messages failed for " + session, e);
        }
    }

    private static void flush(CopyIn copy, StringBuilder batch) throws SQLException {
        if (batch.isEmpty()) {
            return;
        }
        byte[] bytes = batch.toString().getBytes(StandardCharsets.UTF_8);
        copy.writeToCopy(bytes, 0, bytes.length);
        batch.setLength(0);
    }

    /**
     * One line of COPY text format: tab-separated, {@code \N} for null.
     *
     * <p>No escaping is applied and none is needed -- every field is an integer, an ISO date, or a
     * ticker, and a ticker that contained a tab or backslash would be rejected on the way in.
     */
    private static void appendRow(StringBuilder out, SessionRef session, SessionMessage sessionMessage) {
        MarketMessage message = sessionMessage.message();
        String symbol = session.symbol();
        if (symbol.indexOf('\t') >= 0 || symbol.indexOf('\\') >= 0 || symbol.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("symbol is not COPY-safe: " + symbol);
        }
        out.append(symbol)
                .append('\t')
                .append(session.sessionDate())
                .append('\t')
                .append(message.seq())
                .append('\t')
                .append(message.timestampNanos())
                .append('\t')
                .append(message.type().code())
                .append('\t')
                .append(message.orderId())
                .append('\t')
                .append(message.shares())
                .append('\t')
                .append(message.priceTicks())
                .append('\t')
                .append(message.side().direction());
        WindowEdge edge = sessionMessage.edge();
        if (edge == null) {
            out.append("\t\\N\t\\N\t\\N\t\\N");
        } else {
            out.append('\t')
                    .append(edge.askPriceTicks())
                    .append('\t')
                    .append(edge.askShares())
                    .append('\t')
                    .append(edge.bidPriceTicks())
                    .append('\t')
                    .append(edge.bidShares());
        }
        out.append('\n');
    }

    @Override
    public List<SessionMessage> range(SessionRef session, long fromSeqExclusive, long toSeqInclusive) {
        if (toSeqInclusive <= fromSeqExclusive) {
            return List.of();
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(RANGE_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            statement.setLong(3, fromSeqExclusive);
            statement.setLong(4, toSeqInclusive);
            // The window is chosen by the caller and is at most one snapshot interval,
            // so this list is bounded by configuration rather than by session length.
            statement.setFetchSize(8192);
            try (ResultSet rows = statement.executeQuery()) {
                List<SessionMessage> messages = new ArrayList<>();
                while (rows.next()) {
                    messages.add(readRow(rows));
                }
                return messages;
            }
        } catch (SQLException e) {
            throw new StoreException(
                    "reading messages " + fromSeqExclusive + ".." + toSeqInclusive + " for " + session, e);
        }
    }

    private static SessionMessage readRow(ResultSet rows) throws SQLException {
        MarketMessage message = new MarketMessage(
                rows.getLong("seq"),
                rows.getLong("timestamp_nanos"),
                EventType.ofCode(rows.getShort("event_type")),
                rows.getLong("order_id"),
                rows.getInt("shares"),
                rows.getLong("price_ticks"),
                Side.ofDirection(rows.getShort("side")));

        long askPrice = rows.getLong("edge_ask_price_ticks");
        WindowEdge edge = rows.wasNull()
                ? null
                : new WindowEdge(
                        askPrice,
                        rows.getLong("edge_ask_shares"),
                        rows.getLong("edge_bid_price_ticks"),
                        rows.getLong("edge_bid_shares"));
        return new SessionMessage(message, edge);
    }

    @Override
    public OptionalLong lastSeqAtOrBefore(SessionRef session, long timestampNanos) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LAST_SEQ_SQL)) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            statement.setLong(3, timestampNanos);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? OptionalLong.of(rows.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new StoreException("resolving timestamp " + timestampNanos + " for " + session, e);
        }
    }

    @Override
    public long count(SessionRef session) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM market.messages WHERE symbol = ? AND session_date = ?")) {
            statement.setString(1, session.symbol());
            statement.setObject(2, session.sessionDate());
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        } catch (SQLException e) {
            throw new StoreException("counting messages for " + session, e);
        }
    }
}
