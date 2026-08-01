package dev.tape.engine.adapter;

import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.Side;
import dev.tape.engine.model.WindowEdge;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

/**
 * Reads a LOBSTER message file and its orderbook file together, one row at a time.
 *
 * <p>The pair is read in lockstep because row k of the orderbook file is the book after message k,
 * and the deepest level of that row is information the message stream cannot carry (see
 * {@code docs/data-format.md} §10). Ingesting messages without it produces a session that cannot
 * be replayed.
 *
 * <p>Streaming, not buffered: a session is 110 MB across the two files and there is no reason to
 * hold it.
 */
public final class LobsterSessionReader implements Closeable, Iterator<SessionMessage> {

    /** Levels in the extract. Only the deepest is kept; the rest is derivable from the messages. */
    private final int depth;

    private final BufferedReader orderbook;
    private final Stream<MarketMessage> messageStream;
    private final Iterator<MarketMessage> messages;
    private final Path orderbookPath;
    private long row;

    /** Row 1 of the orderbook file, kept so a caller can seed the session's opening book. */
    private long[] firstRow;

    public LobsterSessionReader(Path messageCsv, Path orderbookCsv, int depth) throws IOException {
        if (depth < 1) {
            throw new IllegalArgumentException("depth must be positive, got: " + depth);
        }
        this.depth = depth;
        this.orderbookPath = orderbookCsv;
        this.orderbook = Files.newBufferedReader(orderbookCsv, StandardCharsets.US_ASCII);
        this.messageStream = LobsterMessageReader.stream(messageCsv);
        this.messages = messageStream.iterator();
    }

    @Override
    public boolean hasNext() {
        return messages.hasNext();
    }

    @Override
    public SessionMessage next() {
        if (!messages.hasNext()) {
            throw new NoSuchElementException("message file exhausted");
        }
        MarketMessage message = messages.next();
        row++;
        long[] values = parseRow(readOrderbookLine());
        if (row == 1) {
            firstRow = values;
        }
        int last = (depth - 1) * 4;
        WindowEdge edge = new WindowEdge(values[last], values[last + 1], values[last + 2], values[last + 3]);
        return new SessionMessage(message, edge);
    }

    private String readOrderbookLine() {
        try {
            String line = orderbook.readLine();
            if (line == null) {
                throw new IllegalStateException(
                        orderbookPath + " ended at row " + (row - 1) + " but the message file has more");
            }
            return line;
        } catch (IOException e) {
            throw new UncheckedIOException("reading " + orderbookPath + " at row " + row, e);
        }
    }

    /**
     * The session's opening book: orderbook row 1 with message 1 undone.
     *
     * <p>Row 1 is the state after the first message, so undoing it recovers the liquidity that was
     * already resting when the feed began -- none of which any message describes. Only callable
     * once at least one message has been read.
     */
    public OrderBook openingBook(MarketMessage first) {
        if (firstRow == null) {
            throw new IllegalStateException("read at least one message before asking for the opening book");
        }
        OrderBook book = new OrderBook();
        for (int level = 0; level < depth; level++) {
            long askShares = firstRow[level * 4 + 1];
            long bidShares = firstRow[level * 4 + 3];
            if (askShares > 0) {
                book.seedLevel(Side.SELL, firstRow[level * 4], askShares);
            }
            if (bidShares > 0) {
                book.seedLevel(Side.BUY, firstRow[level * 4 + 2], bidShares);
            }
        }
        long resting = 0;
        for (int level = 0; level < depth; level++) {
            boolean bidSide = first.side() == Side.BUY;
            long price = bidSide ? firstRow[level * 4 + 2] : firstRow[level * 4];
            if (price == first.priceTicks()) {
                resting = bidSide ? firstRow[level * 4 + 3] : firstRow[level * 4 + 1];
            }
        }
        switch (first.type()) {
            case NEW_LIMIT_ORDER -> {
                long before = resting - first.shares();
                if (before < 0) {
                    throw new IllegalStateException("orderbook row 1 holds " + resting + " at " + first.priceTicks()
                            + " but message 1 adds " + first.shares() + "; the files are not a matching pair");
                }
                book.resyncLevel(first.side(), first.priceTicks(), before);
            }
            case PARTIAL_CANCEL, DELETE, VISIBLE_EXECUTION ->
                book.resyncLevel(first.side(), first.priceTicks(), resting + first.shares());
            case HIDDEN_EXECUTION, TRADING_HALT -> {}
            case CROSS_TRADE -> throw new IllegalStateException("cross trade as message 1 is not supported");
        }
        return book;
    }

    private long[] parseRow(String line) {
        long[] values = new long[depth * 4];
        int field = 0;
        int start = 0;
        for (int i = 0; i <= line.length(); i++) {
            if (i == line.length() || line.charAt(i) == ',') {
                if (field >= values.length) {
                    throw new IllegalStateException(orderbookPath + ":" + row + ": more than " + values.length
                            + " columns; is this a level-" + depth + " extract?");
                }
                values[field++] = Long.parseLong(line, start, i, 10);
                start = i + 1;
            }
        }
        if (field != values.length) {
            throw new IllegalStateException(
                    orderbookPath + ":" + row + ": expected " + values.length + " columns, found " + field);
        }
        return values;
    }

    /** Closes both files. The message stream is closed even if closing the orderbook throws. */
    @Override
    public void close() throws IOException {
        try {
            messageStream.close();
        } finally {
            orderbook.close();
        }
    }
}
