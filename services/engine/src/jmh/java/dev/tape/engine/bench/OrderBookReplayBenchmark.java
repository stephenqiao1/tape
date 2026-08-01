package dev.tape.engine.bench;

import dev.tape.engine.adapter.LobsterMessageReader;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/**
 * How fast the book absorbs a full trading day of real messages, single-threaded.
 *
 * <p>Reported in messages per second: {@link OperationsPerInvocation} is the message count, so one
 * JMH "operation" is one message rather than one replay of the day.
 *
 * <h2>What is and is not measured</h2>
 *
 * <p>Parsing is <b>not</b> measured. Both files are read and decoded once during trial setup, so
 * the timed loop touches no I/O and does no CSV work.
 *
 * <p>The timed loop is {@link OrderBook#apply} plus the snapshot re-anchoring the golden test
 * performs. That is not padding: a level-10 LOBSTER extract is a windowed view whose messages
 * cannot describe its own deepest level, so a book fed only messages hits an unexplainable
 * reduction after about 450 of the day's 400,391 rows. Re-anchoring is what makes a full-day replay
 * possible at all, so it belongs in a full-day throughput number. It costs four extra map
 * operations per message, so the figure is a floor for {@code apply} alone, not a ceiling.
 *
 * <p>A fresh, freshly seeded book is built per invocation -- replaying into an already-populated
 * book would measure a different starting state each time.
 *
 * <p>Requires the sample: run {@code scripts/fetch-data.sh} first, then {@code ./gradlew jmh}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class OrderBookReplayBenchmark {

    /** Rows in the AAPL 2012-06-21 sample. Asserted in setup so it cannot drift silently. */
    private static final int MESSAGE_COUNT = 400_391;

    private static final int FILE_DEPTH = 10;

    private static final Path DIR =
            Path.of("..", "..", "data", "raw", "nasdaq", "AAPL", "2012-06-21").normalize();
    private static final Path MESSAGES = DIR.resolve("AAPL_2012-06-21_34200000_57600000_message_10.csv");
    private static final Path ORDERBOOK = DIR.resolve("AAPL_2012-06-21_34200000_57600000_orderbook_10.csv");

    private List<MarketMessage> messages;

    /** Row 1 of the orderbook file, used to seed each fresh book. */
    private long[] seedRow;

    /**
     * The deepest visible level of every row, flattened: ask price, ask shares, bid price, bid
     * shares. Only the edge is kept -- holding all 40 columns of 400k rows would cost 128 MB and
     * none of it is used.
     */
    private long[] edges;

    @Setup(Level.Trial)
    public void load() throws IOException {
        if (!Files.isReadable(MESSAGES) || !Files.isReadable(ORDERBOOK)) {
            throw new IllegalStateException(
                    "sample not found under " + DIR.toAbsolutePath() + " -- run scripts/fetch-data.sh first");
        }
        try (Stream<MarketMessage> stream = LobsterMessageReader.stream(MESSAGES)) {
            messages = stream.toList();
        }
        if (messages.size() != MESSAGE_COUNT) {
            throw new IllegalStateException("expected " + MESSAGE_COUNT + " messages but the file has "
                    + messages.size() + "; update MESSAGE_COUNT or the benchmark reports the wrong rate");
        }

        edges = new long[MESSAGE_COUNT * 4];
        try (BufferedReader reader = Files.newBufferedReader(ORDERBOOK, StandardCharsets.US_ASCII)) {
            for (int row = 0; row < MESSAGE_COUNT; row++) {
                String line = reader.readLine();
                if (line == null) {
                    throw new IllegalStateException("orderbook file ended early at row " + (row + 1));
                }
                long[] parsed = parseRow(line);
                if (row == 0) {
                    seedRow = parsed;
                }
                int last = (FILE_DEPTH - 1) * 4;
                System.arraycopy(parsed, last, edges, row * 4, 4);
            }
        }
    }

    @Benchmark
    @OperationsPerInvocation(MESSAGE_COUNT)
    public void replayFullTradingDay(Blackhole blackhole) {
        OrderBook book = seededBook();
        for (int i = 0; i < MESSAGE_COUNT; i++) {
            blackhole.consume(book.apply(messages.get(i)));

            int e = i * 4;
            long askPrice = edges[e];
            long askShares = edges[e + 1];
            long bidPrice = edges[e + 2];
            long bidShares = edges[e + 3];
            book.discardLevelsWorseThan(Side.SELL, askPrice);
            book.resyncLevel(Side.SELL, askPrice, askShares);
            book.discardLevelsWorseThan(Side.BUY, bidPrice);
            book.resyncLevel(Side.BUY, bidPrice, bidShares);
        }
        blackhole.consume(book);
    }

    /** Same seeding the golden replay uses: row 1 with message 1 undone. */
    private OrderBook seededBook() {
        OrderBook book = new OrderBook();
        for (int level = 0; level < FILE_DEPTH; level++) {
            long askShares = seedRow[level * 4 + 1];
            long bidShares = seedRow[level * 4 + 3];
            if (askShares > 0) {
                book.seedLevel(Side.SELL, seedRow[level * 4], askShares);
            }
            if (bidShares > 0) {
                book.seedLevel(Side.BUY, seedRow[level * 4 + 2], bidShares);
            }
        }
        MarketMessage first = messages.get(0);
        // Message 1 of this sample is a new limit order, so undoing it means removing its shares.
        long current = 0;
        for (int level = 0; level < FILE_DEPTH; level++) {
            if (seedRow[level * 4 + 2] == first.priceTicks()) {
                current = seedRow[level * 4 + 3];
            }
        }
        book.resyncLevel(first.side(), first.priceTicks(), current - first.shares());
        return book;
    }

    private static long[] parseRow(String line) {
        long[] values = new long[FILE_DEPTH * 4];
        int field = 0;
        int start = 0;
        for (int i = 0; i <= line.length(); i++) {
            if (i == line.length() || line.charAt(i) == ',') {
                values[field++] = Long.parseLong(line, start, i, 10);
                start = i + 1;
            }
        }
        if (field != values.length) {
            throw new IllegalStateException("expected " + values.length + " orderbook columns, found " + field);
        }
        return values;
    }
}
