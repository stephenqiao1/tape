package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.ReplayAnchor;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.replay.DeltaFrame;
import dev.tape.engine.replay.FakeClock;
import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.FrameType;
import dev.tape.engine.replay.LevelUpdate;
import dev.tape.engine.replay.PlaybackState;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.replay.ReplaySession;
import dev.tape.engine.replay.SnapshotFrame;
import dev.tape.engine.service.SeekService;
import dev.tape.engine.service.SessionReplay;
import dev.tape.engine.service.SnapshotBuilder;
import dev.tape.engine.surveillance.SurveillanceConfig;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The database-backed replay source, and a whole replay driven from it against real LOBSTER data.
 *
 * <p>{@code ReplaySessionTest} proves the engine's arithmetic against a synthetic session where the
 * answers are calculable. This proves the other thing that matters: that pointing the same engine at
 * the real committed slice, through the real store, reproduces exactly the book a straight
 * reconstruction of the file produces -- and that a client applying nothing but the frames it was
 * sent gets there too.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StoredReplaySourceTest {

    private static final String MESSAGES = "/golden/lobster/aapl-2012-06-21/message_first_1000.csv";
    private static final String ORDERBOOK = "/golden/lobster/aapl-2012-06-21/orderbook_first_1000.csv";

    private static final SessionRef SESSION = new SessionRef("AAPL", LocalDate.of(2012, 6, 21));
    private static final int DEPTH = 10;
    private static final int SNAPSHOT_INTERVAL = 100;

    /**
     * Far below the production page, so 1,000 messages cross fifteen page boundaries. Paging that
     * is only ever exercised with everything already in one page is paging that is not tested.
     */
    private static final int PAGE_SIZE = 64;

    private MessageStore messages;
    private SeekService seekService;
    private List<SessionMessage> fromFile;

    /** The session's opening book, encoded: the state after message 1, exactly as ingest stored it. */
    private byte[] openingImage;

    @BeforeAll
    void loadTheGoldenSlice() throws Exception {
        DataSource dataSource = TimescaleContainer.freshDatabase("storedreplaysourcetest");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        messages = new PostgresMessageStore(dataSource);
        SnapshotStore snapshots = new PostgresSnapshotStore(dataSource);
        seekService = new SeekService(messages, snapshots);

        fromFile = new ArrayList<>(1000);
        OrderBook opening;
        try (LobsterSessionReader reader = new LobsterSessionReader(resource(MESSAGES), resource(ORDERBOOK), DEPTH)) {
            while (reader.hasNext()) {
                fromFile.add(reader.next());
            }
            opening = reader.openingBook(fromFile.get(0).message());
        }
        SessionReplay.apply(opening, fromFile.get(0));
        openingImage = BookImageCodec.encode(opening.image());

        messages.ingest(SESSION, fromFile.iterator());
        snapshots.save(
                SESSION,
                new StoredSnapshot(
                        fromFile.get(0).seq(),
                        fromFile.get(0).timestampNanos(),
                        BookImageCodec.FORMAT_VERSION,
                        opening.restingOrderCount(),
                        openingImage));
        new SnapshotBuilder(messages, snapshots, SNAPSHOT_INTERVAL).build(SESSION);
    }

    // ---------------------------------------------------------------- the source

    @Test
    void reportsTheSessionBoundsFromTheStoredMessages() {
        try (StoredReplaySource source = source()) {
            assertThat(source.firstTimestampNanos()).isEqualTo(fromFile.get(0).timestampNanos());
            assertThat(source.lastTimestampNanos())
                    .isEqualTo(fromFile.get(fromFile.size() - 1).timestampNanos());
        }
    }

    @Test
    void readsEveryMessageOnceInSeqOrderAcrossManyPages() {
        try (StoredReplaySource source = source()) {
            source.open();

            List<SessionMessage> read = new ArrayList<>();
            List<SessionMessage> batch;
            // A limit that is not a multiple of the page size, so a batch boundary and a page
            // boundary almost never coincide.
            while (!(batch = source.next(Long.MAX_VALUE, 37)).isEmpty()) {
                read.addAll(batch);
            }

            // open() applied message 1, so the forward read starts at 2.
            assertThat(read.stream().map(SessionMessage::seq).toList())
                    .isEqualTo(
                            fromFile.stream().map(SessionMessage::seq).skip(1).toList());
        }
    }

    @Test
    void stopsAtTheTimestampItWasGivenRatherThanOverrunning() {
        long cutoff = fromFile.get(400).timestampNanos();
        try (StoredReplaySource source = source()) {
            source.open();

            List<SessionMessage> batch = source.next(cutoff, 10_000);

            assertThat(batch).isNotEmpty();
            assertThat(batch)
                    .allSatisfy(message -> assertThat(message.timestampNanos()).isLessThanOrEqualTo(cutoff));
            // Timestamps repeat, so the boundary is "everything at or before", never a partial
            // instant -- the same rule SeekService resolves a seek by.
            long lastRead = batch.get(batch.size() - 1).seq();
            assertThat(fromFile.stream()
                            .filter(m -> m.timestampNanos() <= cutoff)
                            .map(SessionMessage::seq)
                            .max(Comparator.naturalOrder()))
                    .contains(lastRead);
        }
    }

    @Test
    void neverReturnsMoreThanTheLimitItWasGiven() {
        try (StoredReplaySource source = source()) {
            source.open();
            assertThat(source.next(Long.MAX_VALUE, 5)).hasSize(5);
            assertThat(source.next(3)).hasSize(3);
        }
    }

    @Test
    void repositioningMovesTheCursorSoTheNextReadContinuesFromThere() {
        SessionMessage target = fromFile.get(600);
        try (StoredReplaySource source = source()) {
            source.open();
            source.next(Long.MAX_VALUE, 50);

            ReplayAnchor anchor = source.at(target.timestampNanos());

            assertThat(anchor.timestampNanos()).isEqualTo(target.timestampNanos());
            List<SessionMessage> after = source.next(1);
            assertThat(after).singleElement().satisfies(message -> assertThat(message.seq())
                    .as("a read after a seek continues from the seek, not from where it had got to")
                    .isEqualTo(anchor.seq() + 1));
        }
    }

    @Test
    void seekingRestoresExactlyTheBookAFullReplayWouldHave() {
        SessionMessage target = fromFile.get(750);
        try (StoredReplaySource source = source()) {
            ReplayAnchor anchor = source.at(target.timestampNanos());

            assertThat(BookImageCodec.encode(anchor.book().image())).isEqualTo(replayTo(anchor.seq()));
        }
    }

    @Test
    void clampsAPositionOutsideTheSessionInsteadOfFailing() {
        try (StoredReplaySource source = source()) {
            assertThat(source.at(0).timestampNanos()).isEqualTo(source.firstTimestampNanos());
            assertThat(source.at(Long.MAX_VALUE).timestampNanos()).isEqualTo(source.lastTimestampNanos());
        }
    }

    @Test
    void refusesASessionThatWasNeverIngested() {
        // Not an empty replay: that is indistinguishable from a day the symbol did not trade.
        assertThatThrownBy(() -> new StoredReplaySource(
                        messages, seekService, new SessionRef("MSFT", LocalDate.of(2012, 6, 21))))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("no messages ingested");
    }

    // ---------------------------------------------------------------- a whole replay, end to end

    @Test
    void replayingTheWholeSessionReproducesTheBookAFullReconstructionProduces() {
        ReplayConfig config = ReplayConfig.defaults().withDepth(DEPTH);
        FakeClock clock = new FakeClock();
        List<Frame> frames = new ArrayList<>();

        try (StoredReplaySource source = source()) {
            ReplaySession replay = new ReplaySession(
                    "golden-replay",
                    SESSION,
                    source,
                    clock,
                    config,
                    SurveillanceConfig.defaults(),
                    ReplayConfig.MAX_SPEED);
            frames.addAll(replay.open());
            frames.addAll(replay.play());
            for (int tick = 0; tick < 200 && replay.state() != PlaybackState.STOPPED; tick++) {
                clock.advanceNanos(config.tickIntervalNanos());
                frames.addAll(replay.tick());
            }

            assertThat(replay.state())
                    .as("1,000 messages spanning under a second replay well inside 200 ticks at 1000x")
                    .isEqualTo(PlaybackState.STOPPED);

            // The reference: the same file replayed straight through, with no engine involved.
            BookSnapshot expected = referenceBook().snapshot(DEPTH);

            replay.requestResync();
            SnapshotFrame finalBook = frames(replay.tick(), SnapshotFrame.class).get(0);
            assertThat(finalBook.bids()).isEqualTo(expected.bids());
            assertThat(finalBook.asks()).isEqualTo(expected.asks());

            // And the frame stream on its own was enough to get there: a client that only ever
            // applied snapshots and deltas holds the same book.
            ClientBook client = new ClientBook();
            frames.forEach(client::apply);
            assertThat(client.bids()).isEqualTo(expected.bids());
            assertThat(client.asks()).isEqualTo(expected.asks());
        }
    }

    @Test
    void putsEveryExecutionInTheSessionOnTheTape() {
        ReplayConfig config = ReplayConfig.defaults().withDepth(DEPTH);
        FakeClock clock = new FakeClock();

        try (StoredReplaySource source = source()) {
            ReplaySession replay = new ReplaySession(
                    "tape-replay",
                    SESSION,
                    source,
                    clock,
                    config,
                    SurveillanceConfig.defaults(),
                    ReplayConfig.MAX_SPEED);
            List<Frame> frames = new ArrayList<>(replay.open());
            frames.addAll(replay.play());
            for (int tick = 0; tick < 200 && replay.state() != PlaybackState.STOPPED; tick++) {
                clock.advanceNanos(config.tickIntervalNanos());
                frames.addAll(replay.tick());
            }

            long expected = fromFile.stream()
                    .skip(1)
                    .filter(message -> switch (message.message().type()) {
                        case VISIBLE_EXECUTION, HIDDEN_EXECUTION -> true;
                        default -> false;
                    })
                    .count();
            long onTheTape = frames.stream()
                    .filter(frame -> frame.type() == FrameType.TRADES)
                    .map(dev.tape.engine.replay.TradesFrame.class::cast)
                    .mapToLong(frame -> frame.trades().size() + frame.omitted())
                    .sum();

            assertThat(expected).as("the golden slice does contain executions").isPositive();
            assertThat(onTheTape).isEqualTo(expected);
        }
    }

    // ---------------------------------------------------------------- helpers

    private StoredReplaySource source() {
        return new StoredReplaySource(messages, seekService, SESSION, PAGE_SIZE);
    }

    private static Path resource(String name) throws Exception {
        return Path.of(
                Objects.requireNonNull(StoredReplaySourceTest.class.getResource(name), "missing fixture: " + name)
                        .toURI());
    }

    /** The book after the whole file, built without the replay engine so it is an independent answer. */
    private OrderBook referenceBook() {
        return replayThrough(Long.MAX_VALUE);
    }

    private byte[] replayTo(long seq) {
        return BookImageCodec.encode(replayThrough(seq).image());
    }

    /**
     * The book after every message up to {@code seq}, replayed straight from the CSV.
     *
     * <p>Driven from the file rather than from the database on purpose: a store that dropped rows
     * could not corrupt both sides of the comparison alike.
     */
    private OrderBook replayThrough(long seq) {
        OrderBook book = OrderBook.restore(BookImageCodec.decode(openingImage));
        for (SessionMessage message : fromFile) {
            // The opening image already includes message 1.
            if (message.seq() <= 1) {
                continue;
            }
            if (message.seq() > seq) {
                break;
            }
            SessionReplay.apply(book, message);
        }
        return book;
    }

    private static <T extends Frame> List<T> frames(List<Frame> frames, Class<T> type) {
        List<T> matching =
                frames.stream().filter(type::isInstance).map(type::cast).toList();
        assertThat(matching)
                .as("expected at least one %s", type.getSimpleName())
                .isNotEmpty();
        return matching;
    }

    /** The top-N book a client would hold, given only the frames it received. */
    private static final class ClientBook {

        private final NavigableMap<Long, Long> bids = new TreeMap<>(Comparator.reverseOrder());
        private final NavigableMap<Long, Long> asks = new TreeMap<>();

        void apply(Frame frame) {
            if (frame instanceof SnapshotFrame snapshot) {
                bids.clear();
                asks.clear();
                snapshot.bids().forEach(level -> bids.put(level.priceTicks(), level.shares()));
                snapshot.asks().forEach(level -> asks.put(level.priceTicks(), level.shares()));
            } else if (frame instanceof DeltaFrame delta) {
                for (LevelUpdate change : delta.changes()) {
                    NavigableMap<Long, Long> side = change.side() == Side.BUY ? bids : asks;
                    if (change.shares() == 0) {
                        side.remove(change.priceTicks());
                    } else {
                        side.put(change.priceTicks(), change.shares());
                    }
                }
            }
        }

        List<BookLevel> bids() {
            return levels(bids);
        }

        List<BookLevel> asks() {
            return levels(asks);
        }

        private static List<BookLevel> levels(NavigableMap<Long, Long> side) {
            List<BookLevel> out = new ArrayList<>(side.size());
            for (Map.Entry<Long, Long> level : side.entrySet()) {
                out.add(new BookLevel(level.getKey(), level.getValue()));
            }
            return out;
        }
    }
}
