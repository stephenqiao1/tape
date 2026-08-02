package dev.tape.engine.ingest.itch;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.Side;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A whole symbol's day of real ITCH, through the parser and into the book.
 *
 * <p>{@code Itch50GoldenTest} proves the fields come out right. This proves the <em>stream</em> comes
 * out right, which is a different claim: a parser can decode every field correctly and still build a
 * wrong book, because the hard part of ITCH is not the fields but what the format leaves out. An
 * execute names an order reference and no price; a delete names a reference and no size; a replace is
 * two book operations wearing one message. All of that has to be reconstructed, and none of it is
 * checkable field by field.
 *
 * <h2>The fixture</h2>
 *
 * <p>{@code hyg-2019-12-30.itch50} is every frame in the sample belonging to HYG -- the iShares
 * high-yield corporate bond ETF -- extracted by stock locate, in file order, from the first byte of
 * the day. 8,898 frames: 4,307 adds, 3,688 deletes, 384 replaces, 238 executes, 80 cancels, 92
 * attributed adds, 79 non-displayable trades and 29 executes with price.
 *
 * <p>Starting from the first byte matters. The book opens empty and every reduction in the stream
 * has to find an order this parser itself put there -- no pre-existing liquidity, no unattributed
 * pool, nowhere for a mis-enriched price or a wrong side to hide. {@link OrderBook} counts those in
 * {@code unmatchedReductions()}, and this test asserts it is zero.
 *
 * <h2>Why there is no LOBSTER cross-check</h2>
 *
 * <p>The task asks for one against an overlapping day, and there is none to be had. NASDAQ's oldest
 * published TotalView-ITCH 5.0 sample is 2018-01-30; LOBSTER's free sample is 2012-06-21, and the
 * 5.0 protocol did not exist then. The two sets do not overlap by six years, so the task's own
 * fallback applies: invariants, plus hand-verified fields, plus -- beyond what was asked -- an
 * independently computed expected book.
 *
 * <h2>What "independently computed" means here</h2>
 *
 * <p>{@code hyg-2019-12-30.book.tsv} is written by {@code scripts/itch-golden.py}, which replays the
 * same stream with its own order index and its own two sides and shares no code with anything in
 * this repository. Every price level on both sides is in it, not just the top, so a book that is
 * right at the touch and wrong three levels down does not pass.
 */
class ItchBookConsistencyTest {

    private static final String SLICE = "golden/itch/hyg-2019-12-30.itch50";
    private static final String EXPECTED = "golden/itch/hyg-2019-12-30.book.tsv";
    private static final String SYMBOL = "HYG";

    private static Map<String, Long> expected;

    @BeforeAll
    static void loadExpectations() {
        expected = new LinkedHashMap<>();
        for (String line : text(EXPECTED).split("\n")) {
            if (line.isBlank() || line.startsWith("#") || line.startsWith("key\t")) {
                continue;
            }
            String[] pair = line.split("\t", -1);
            expected.put(pair[0], Long.parseLong(pair[1]));
        }
    }

    /**
     * The whole stream, applied. The assertions are on the book that comes out the other end.
     *
     * <p>{@link OrderBook#apply} throws on anything it cannot reconcile -- a reduction larger than
     * what rests on that order, a level that does not exist at the price the parser supplied, a
     * state that would cross the book -- so simply reaching the end is already an assertion that
     * 8,897 messages of reference enrichment were all self-consistent. The explicit checks are what
     * turn that into a statement about the numbers as well as about the absence of exceptions.
     */
    @Test
    void buildsTheBookAnIndependentImplementationBuildsFromTheSameStream() {
        Replay replay = replay();
        OrderBook book = replay.book();

        assertThat(book.bestBidTicks()).as("best bid").isEqualTo(expected.get("bestBidTicks"));
        assertThat(book.bestAskTicks()).as("best ask").isEqualTo(expected.get("bestAskTicks"));
        assertThat(book.levelCount(Side.BUY))
                .as("bid levels")
                .isEqualTo(expected.get("bidLevels").intValue());
        assertThat(book.levelCount(Side.SELL))
                .as("ask levels")
                .isEqualTo(expected.get("askLevels").intValue());
        assertThat(book.totalShares(Side.BUY)).as("bid shares").isEqualTo(expected.get("bidShares"));
        assertThat(book.totalShares(Side.SELL)).as("ask shares").isEqualTo(expected.get("askShares"));
        assertThat(book.restingOrderCount()).as("resting orders").isEqualTo(expected.get("restingOrders"));
    }

    /** Every level on both sides, not only the touch. */
    @Test
    void agreesOnEveryPriceLevelOnBothSides() {
        OrderBook book = replay().book();

        Map<Side, Map<Long, Long>> actual = new EnumMap<>(Side.class);
        actual.put(Side.BUY, levels(book, Side.BUY));
        actual.put(Side.SELL, levels(book, Side.SELL));

        Map<Side, Map<Long, Long>> want = new EnumMap<>(Side.class);
        want.put(Side.BUY, new LinkedHashMap<>());
        want.put(Side.SELL, new LinkedHashMap<>());
        for (Map.Entry<String, Long> entry : expected.entrySet()) {
            if (entry.getKey().startsWith("bid.")) {
                want.get(Side.BUY).put(Long.parseLong(entry.getKey().substring(4)), entry.getValue());
            } else if (entry.getKey().startsWith("ask.")) {
                want.get(Side.SELL).put(Long.parseLong(entry.getKey().substring(4)), entry.getValue());
            }
        }

        assertThat(actual.get(Side.BUY)).as("every bid level and its shares").isEqualTo(want.get(Side.BUY));
        assertThat(actual.get(Side.SELL)).as("every ask level and its shares").isEqualTo(want.get(Side.SELL));
    }

    /**
     * The invariants that hold whatever the numbers are.
     *
     * <p>These are the ones that would catch a change nobody thought to regenerate the fixture for.
     */
    @Test
    void holdsItsInvariantsThroughTheWholeStream() {
        Replay replay = replay();
        OrderBook book = replay.book();

        assertThat(book.bestBidTicks())
                .as("a book with 8,898 frames of traffic in it is not empty")
                .isNotNull();
        assertThat(book.bestAskTicks()).isNotNull();
        assertThat(book.bestBidTicks()).as("the book must never be crossed").isLessThan(book.bestAskTicks());

        assertThat(book.unmatchedReductions())
                .as("the stream starts at the first byte of the day, so every reduction must have"
                        + " found the order this parser added -- at the price and on the side it"
                        + " reconstructed. A single mis-enriched event would land here.")
                .isZero();

        assertThat(book.queuedOrderCount())
                .as("the level queues and the order index must hold the same orders")
                .isEqualTo(book.restingOrderCount());

        long bidLevelShares = levels(book, Side.BUY).values().stream()
                .mapToLong(Long::longValue)
                .sum();
        long askLevelShares = levels(book, Side.SELL).values().stream()
                .mapToLong(Long::longValue)
                .sum();
        assertThat(bidLevelShares)
                .as("the sum over levels must equal the side total")
                .isEqualTo(book.totalShares(Side.BUY));
        assertThat(askLevelShares).isEqualTo(book.totalShares(Side.SELL));
        assertThat(book.totalShares(Side.BUY)).isPositive();
        assertThat(book.totalShares(Side.SELL)).isPositive();

        // The parser's own view has to agree with the book's, and the two count independently:
        // ItchOrderIndex removes on delete and on full execution, OrderBook unlinks on the same
        // events but from a completely separate structure.
        assertThat(replay.source().orders().size())
                .as("the parser's live-order index and the book's resting orders must agree")
                .isEqualTo((int) book.restingOrderCount());
        assertThat(replay.source().unknownOrderEvents())
                .as("nothing in this stream references an order the parser never saw")
                .isZero();
    }

    /**
     * The extraction is symbol-pure, and the filter agrees with it.
     *
     * <p>The fixture was pulled out of the full sample by stock locate, so it is what a filtered
     * decode of the whole file produces. Two things make that checkable without the 821 MB file:
     * every message that carries a symbol carries this one, and asking the filter for HYG admits
     * exactly as many messages as asking it for everything.
     */
    @Test
    void containsOnlyTheOneSymbolAndTheFilterAdmitsAllOfIt() {
        byte[] bytes = bytes(SLICE);

        Itch50Decoder everything = new Itch50Decoder(ByteBuffer.wrap(bytes), new ItchSymbolFilter());
        long unfiltered = 0;
        long symbolBearing = 0;
        while (everything.next()) {
            unfiltered++;
            byte type = everything.messageType();
            if (type == Itch50.ADD_ORDER || type == Itch50.ADD_ORDER_ATTRIBUTED || type == Itch50.TRADE_NON_CROSS) {
                assertThat(ItchSymbolFilter.decode(everything.stock())).isEqualTo(SYMBOL);
                symbolBearing++;
            }
        }

        Itch50Decoder filtered = new Itch50Decoder(ByteBuffer.wrap(bytes), new ItchSymbolFilter(SYMBOL));
        long admitted = 0;
        while (filtered.next()) {
            admitted++;
        }

        assertThat(symbolBearing)
                .as("adds and trades carry a symbol; all of them are HYG")
                .isPositive();
        assertThat(admitted)
                .as("filtering for HYG discards nothing in a HYG-only stream")
                .isEqualTo(unfiltered);
        assertThat(filtered.messagesFiltered()).isZero();
        assertThat(filtered.framesRead()).isEqualTo(expected.get("frames"));
    }

    /** Message counts, so a fixture that silently lost a type is caught before the book is. */
    @Test
    void seesEveryMessageTypeTheFixtureWasBuiltToContain() {
        byte[] bytes = bytes(SLICE);
        Itch50Decoder decoder = new Itch50Decoder(ByteBuffer.wrap(bytes), new ItchSymbolFilter(SYMBOL));

        Map<Character, Long> seen = new HashMap<>();
        while (decoder.next()) {
            seen.merge((char) decoder.messageType(), 1L, Long::sum);
        }

        for (char type : "AFECXDUP".toCharArray()) {
            Long want = expected.get("count." + type);
            assertThat(want)
                    .as("the fixture must contain type %s".formatted(type))
                    .isNotNull();
            assertThat(seen.get(type)).as("count of type %s".formatted(type)).isEqualTo(want);
        }
        assertThat(decoder.messagesSkippedUnknownType()).isZero();
    }

    // --- helpers --------------------------------------------------------------------------

    private record Replay(OrderBook book, Itch50MessageSource source, long applied) {}

    private static Replay replay() {
        Itch50MessageSource source =
                new Itch50MessageSource(ByteBuffer.wrap(bytes(SLICE)), new ItchSymbolFilter(SYMBOL));
        OrderBook book = new OrderBook();
        long applied = 0;
        long previousTimestamp = 0;
        try (source) {
            while (source.next()) {
                assertThat(source.timestampNanos())
                        .as("ITCH is in feed order, so timestamps never go backwards")
                        .isGreaterThanOrEqualTo(previousTimestamp);
                previousTimestamp = source.timestampNanos();
                assertThat(source.type()).isNotEqualTo(EventType.CROSS_TRADE);

                book.apply(source.materialise());
                applied++;
            }
        }
        assertThat(applied).as("the stream produced events").isPositive();
        return new Replay(book, source, applied);
    }

    /** Every level on a side, best first, as price to shares. */
    private static Map<Long, Long> levels(OrderBook book, Side side) {
        BookSnapshot snapshot = book.snapshot(Integer.MAX_VALUE);
        Map<Long, Long> out = new LinkedHashMap<>();
        for (BookLevel level : side == Side.BUY ? snapshot.bids() : snapshot.asks()) {
            out.put(level.priceTicks(), level.shares());
        }
        return out;
    }

    private static byte[] bytes(String name) {
        try (InputStream in = ItchBookConsistencyTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("missing test resource " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + name, e);
        }
    }

    private static String text(String name) {
        return new String(bytes(name), StandardCharsets.UTF_8);
    }
}
