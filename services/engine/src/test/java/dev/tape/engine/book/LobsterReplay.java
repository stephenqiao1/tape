package dev.tape.engine.book;

import dev.tape.engine.adapter.LobsterMessageReader;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Replays a LOBSTER message file through an {@link OrderBook} and checks the book against the
 * matching orderbook file after every single message.
 *
 * <p>Test-only. It lives here rather than in {@code adapter} because nothing in production needs to
 * read LOBSTER's orderbook file -- that file is ground truth for this test and nothing else.
 *
 * <h2>Why the top {@value #VALIDATED_DEPTH} and not the top 10</h2>
 *
 * <p>A level-10 LOBSTER extract is a <em>windowed</em> view, and its message file only contains
 * events inside that window. Liquidity enters and leaves the 10th level from depth the messages
 * never describe: measured over the full sample, 210,942 of 400,390 transitions (52.68%) change the
 * deepest visible level in a way no message explains, while <b>0</b> transitions have an
 * unexplained change strictly inside the window.
 *
 * <p>So the 10th level is not reconstructible from this feed, by anyone, ever -- and the nine above
 * it are reconstructible exactly. This harness therefore validates the top nine, and after each
 * comparison re-anchors the far edge from the orderbook file via {@link OrderBook#resyncLevel} --
 * injecting only the information the message stream provably cannot carry, and never information it
 * could have.
 */
final class LobsterReplay {

    /** LOBSTER extract depth. */
    static final int FILE_DEPTH = 10;

    /** Depth the message stream can actually explain; see the class note. */
    static final int VALIDATED_DEPTH = 9;

    private LobsterReplay() {}

    /** What a replay found. {@code divergence} is null when every row matched. */
    record Result(long rowsCompared, Divergence divergence, OrderBook book) {
        boolean matched() {
            return divergence == null;
        }
    }

    /** The first row where the book and the file disagreed, with everything needed to debug it. */
    record Divergence(long messageIndex, String rawMessage, int level, String expected, String actual) {

        String describe() {
            return """
                    first divergence at message %d (level %d of the top %d)
                      message : %s
                      expected: %s
                      actual  : %s"""
                    .formatted(messageIndex, level, VALIDATED_DEPTH, rawMessage, expected, actual);
        }
    }

    /**
     * Seeds a book from row 1 of the orderbook file, then replays every message, comparing after
     * each one. Stops at the first divergence and reports it.
     */
    static Result replay(Path messageCsv, Path orderbookCsv) throws IOException {
        try (BufferedReader books = Files.newBufferedReader(orderbookCsv, StandardCharsets.US_ASCII);
                Stream<MarketMessage> messages = LobsterMessageReader.stream(messageCsv)) {

            Iterator<MarketMessage> it = messages.iterator();
            if (!it.hasNext()) {
                throw new IllegalArgumentException("empty message file: " + messageCsv);
            }
            String firstBookLine = books.readLine();
            if (firstBookLine == null) {
                throw new IllegalArgumentException("empty orderbook file: " + orderbookCsv);
            }

            MarketMessage first = it.next();
            OrderBook book = seedFromFirstRow(parseRow(firstBookLine, orderbookCsv, 1), first);

            long index = 0;
            String bookLine = firstBookLine;
            MarketMessage message = first;
            while (true) {
                index++;
                book.apply(message);

                long[] expected = parseRow(bookLine, orderbookCsv, index);
                Divergence divergence = compare(book, expected, index, message);
                if (divergence != null) {
                    return new Result(index, divergence, book);
                }
                reanchorEdge(book, expected);

                if (!it.hasNext()) {
                    break;
                }
                message = it.next();
                bookLine = books.readLine();
                if (bookLine == null) {
                    throw new IllegalArgumentException(
                            "orderbook file ended at row " + index + " but the message file has more");
                }
            }
            if (books.readLine() != null) {
                throw new IllegalArgumentException("orderbook file has more rows than the message file");
            }
            return new Result(index, null, book);
        }
    }

    /**
     * Row 1 of the orderbook file is the state <em>after</em> message 1, so undoing message 1 gives
     * the book as it stood before the file began. That pre-existing liquidity has no order ids,
     * which is exactly what {@link OrderBook#seedLevel} is for.
     */
    private static OrderBook seedFromFirstRow(long[] row, MarketMessage first) {
        OrderBook book = new OrderBook();
        for (int level = 0; level < FILE_DEPTH; level++) {
            long askPrice = row[level * 4];
            long askShares = row[level * 4 + 1];
            long bidPrice = row[level * 4 + 2];
            long bidShares = row[level * 4 + 3];
            if (askShares > 0) {
                book.seedLevel(Side.SELL, askPrice, askShares);
            }
            if (bidShares > 0) {
                book.seedLevel(Side.BUY, bidPrice, bidShares);
            }
        }
        undo(book, first);
        return book;
    }

    private static void undo(OrderBook book, MarketMessage message) {
        Side side = message.side();
        long price = message.priceTicks();
        long current = sharesAt(book, side, price);
        switch (message.type()) {
            case NEW_LIMIT_ORDER -> {
                long before = current - message.shares();
                if (before < 0) {
                    throw new IllegalStateException("cannot undo message 1: row 1 holds " + current + " at " + price
                            + " but the message adds " + message.shares());
                }
                book.resyncLevel(side, price, before);
            }
            case PARTIAL_CANCEL, DELETE, VISIBLE_EXECUTION -> book.resyncLevel(side, price, current + message.shares());
            // Hidden executions and halts never moved the book, so there is nothing to undo.
            case HIDDEN_EXECUTION, TRADING_HALT -> {}
            case CROSS_TRADE -> throw new IllegalStateException("cross trade as message 1 is not supported");
        }
    }

    private static long sharesAt(OrderBook book, Side side, long priceTicks) {
        for (BookLevel level : sideLevels(book.snapshot(FILE_DEPTH), side)) {
            if (level.priceTicks() == priceTicks) {
                return level.shares();
            }
        }
        return 0L;
    }

    private static List<BookLevel> sideLevels(BookSnapshot snapshot, Side side) {
        return side == Side.BUY ? snapshot.bids() : snapshot.asks();
    }

    private static Divergence compare(OrderBook book, long[] expected, long index, MarketMessage message) {
        BookSnapshot snapshot = book.snapshot(VALIDATED_DEPTH);
        for (int level = 0; level < VALIDATED_DEPTH; level++) {
            long expectedAskPrice = expected[level * 4];
            long expectedAskShares = expected[level * 4 + 1];
            long expectedBidPrice = expected[level * 4 + 2];
            long expectedBidShares = expected[level * 4 + 3];

            BookLevel ask = level < snapshot.asks().size() ? snapshot.asks().get(level) : null;
            BookLevel bid = level < snapshot.bids().size() ? snapshot.bids().get(level) : null;

            boolean askOk = ask != null && ask.priceTicks() == expectedAskPrice && ask.shares() == expectedAskShares;
            boolean bidOk = bid != null && bid.priceTicks() == expectedBidPrice && bid.shares() == expectedBidShares;
            if (!askOk || !bidOk) {
                return new Divergence(
                        index,
                        raw(message),
                        level + 1,
                        "ask %d x%d | bid %d x%d"
                                .formatted(expectedAskPrice, expectedAskShares, expectedBidPrice, expectedBidShares),
                        "ask %s | bid %s".formatted(describe(ask), describe(bid)));
            }
        }
        return null;
    }

    private static String describe(BookLevel level) {
        return level == null ? "<absent>" : "%d x%d".formatted(level.priceTicks(), level.shares());
    }

    private static String raw(MarketMessage m) {
        return "seq=%d nanos=%d type=%s id=%d shares=%d price=%d side=%s"
                .formatted(m.seq(), m.timestampNanos(), m.type(), m.orderId(), m.shares(), m.priceTicks(), m.side());
    }

    /**
     * Replaces the book's far edge with the file's 10th level. Everything worse than that price is
     * dropped, because the file says nothing about it and the messages never will.
     */
    private static void reanchorEdge(OrderBook book, long[] expected) {
        int last = FILE_DEPTH - 1;
        long askPrice = expected[last * 4];
        long askShares = expected[last * 4 + 1];
        long bidPrice = expected[last * 4 + 2];
        long bidShares = expected[last * 4 + 3];

        book.discardLevelsWorseThan(Side.SELL, askPrice);
        book.resyncLevel(Side.SELL, askPrice, askShares);
        book.discardLevelsWorseThan(Side.BUY, bidPrice);
        book.resyncLevel(Side.BUY, bidPrice, bidShares);
    }

    private static long[] parseRow(String line, Path source, long row) {
        long[] values = new long[FILE_DEPTH * 4];
        int field = 0;
        int start = 0;
        for (int i = 0; i <= line.length(); i++) {
            if (i == line.length() || line.charAt(i) == ',') {
                if (field >= values.length) {
                    throw new IllegalArgumentException(
                            source + ":" + row + ": more than " + values.length + " columns");
                }
                values[field++] = Long.parseLong(line, start, i, 10);
                start = i + 1;
            }
        }
        if (field != values.length) {
            throw new IllegalArgumentException(
                    source + ":" + row + ": expected " + values.length + " columns, found " + field);
        }
        return values;
    }

    /** Wraps {@link IOException} so callers can use this inside lambdas and streams. */
    static Result replayUnchecked(Path messageCsv, Path orderbookCsv) {
        try {
            return replay(messageCsv, orderbookCsv);
        } catch (IOException e) {
            throw new UncheckedIOException("replay failed", e);
        }
    }
}
