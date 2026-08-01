package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.service.SeekService;
import dev.tape.engine.service.SessionReplay;
import dev.tape.engine.service.SnapshotBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Seeking to an arbitrary timestamp, against a real TimescaleDB holding a real trading day.
 *
 * <p>Disabled unless {@code scripts/fetch-data.sh} has been run: {@code data/} is gitignored and CI
 * has no copy. {@link SeekServiceSmallSessionTest} covers the same paths on a committed fixture so
 * CI still enforces them.
 *
 * <p>The reference the seek is checked against is a full replay from the session's opening book,
 * driven from the <em>files</em> rather than from the database. That matters: if the reference read
 * the same rows through the same store, a store that dropped or reordered messages would corrupt
 * both sides identically and the test would still pass.
 */
@EnabledIf("sampleIsPresent")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SeekServiceTest {

    private static final Path DIR =
            Path.of("..", "..", "data", "raw", "nasdaq", "AAPL", "2012-06-21").normalize();
    private static final Path MESSAGES = DIR.resolve("AAPL_2012-06-21_34200000_57600000_message_10.csv");
    private static final Path ORDERBOOK = DIR.resolve("AAPL_2012-06-21_34200000_57600000_orderbook_10.csv");

    private static final SessionRef SESSION = new SessionRef("AAPL", LocalDate.of(2012, 6, 21));
    private static final int DEPTH = 10;
    private static final int SNAPSHOT_INTERVAL = 10_000;
    private static final int SEEK_SAMPLES = 50;

    /** Fixed seed: a flaky test is a broken test, and "random" must not mean "different each run". */
    private static final long SEED = 20_120_621L;

    static boolean sampleIsPresent() {
        return Files.isReadable(MESSAGES) && Files.isReadable(ORDERBOOK);
    }

    private SeekService seekService;

    /** The whole session, read once from the files. The independent reference for every assertion. */
    private List<SessionMessage> fromFile;

    private byte[] openingImage;

    @BeforeAll
    void loadSessionAndBuildSnapshots() throws Exception {
        DataSource dataSource = TimescaleContainer.freshDatabase("seekservicetest");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        MessageStore messages = new PostgresMessageStore(dataSource);
        SnapshotStore snapshots = new PostgresSnapshotStore(dataSource);
        seekService = new SeekService(messages, snapshots);

        fromFile = new ArrayList<>(400_391);
        OrderBook opening;
        try (LobsterSessionReader reader = new LobsterSessionReader(MESSAGES, ORDERBOOK, DEPTH)) {
            while (reader.hasNext()) {
                fromFile.add(reader.next());
            }
            opening = reader.openingBook(fromFile.get(0).message());
        }
        SessionReplay.apply(opening, fromFile.get(0));
        openingImage = BookImageCodec.encode(opening.image());

        long started = System.nanoTime();
        long rows = messages.ingest(SESSION, fromFile.iterator());
        long ingestNanos = System.nanoTime() - started;

        snapshots.save(
                SESSION,
                new StoredSnapshot(
                        fromFile.get(0).seq(),
                        fromFile.get(0).timestampNanos(),
                        BookImageCodec.FORMAT_VERSION,
                        opening.restingOrderCount(),
                        openingImage));

        long snapshotStarted = System.nanoTime();
        SnapshotBuilder.Result built = new SnapshotBuilder(messages, snapshots, SNAPSHOT_INTERVAL).build(SESSION);
        long snapshotNanos = System.nanoTime() - snapshotStarted;

        report(
                """

                ingest and snapshot build
                  messages ingested : %d in %.2f s  (%,d rows/sec via COPY)
                  snapshots written : %d every %,d messages in %.2f s
                  image bytes total : %,d  (%,d bytes each on average)
                """
                        .formatted(
                                rows,
                                ingestNanos / 1e9,
                                Math.round(rows * 1e9 / ingestNanos),
                                built.snapshotsWritten(),
                                SNAPSHOT_INTERVAL,
                                snapshotNanos / 1e9,
                                built.imageBytes(),
                                built.imageBytes() / Math.max(1, built.snapshotsWritten())));

        assertThat(rows).isEqualTo(400_391L);
        assertThat(messages.count(SESSION)).isEqualTo(400_391L);
    }

    @Test
    void seekMatchesAFullReplayAtFiftyRandomTimestamps() {
        long firstNanos = fromFile.get(0).timestampNanos();
        long lastNanos = fromFile.get(fromFile.size() - 1).timestampNanos();
        Random random = new Random(SEED);

        List<Long> latenciesNanos = new ArrayList<>(SEEK_SAMPLES);
        long totalReplayed = 0;

        for (int sample = 0; sample < SEEK_SAMPLES; sample++) {
            long target = firstNanos + Math.floorMod(random.nextLong(), lastNanos - firstNanos + 1);

            long started = System.nanoTime();
            SeekService.Seek seek = seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), target);
            latenciesNanos.add(System.nanoTime() - started);
            totalReplayed += seek.messagesReplayed();

            byte[] expected = replayFromFileTo(seek.seq());
            byte[] actual = BookImageCodec.encode(seek.book().image());

            assertThat(actual)
                    .as(
                            "seek to %d ns (seq %d, from snapshot %d, %d messages replayed) must equal a full replay",
                            target, seek.seq(), seek.snapshotSeq(), seek.messagesReplayed())
                    .isEqualTo(expected);
        }

        List<Long> sorted = latenciesNanos.stream().sorted().toList();
        long p50 = sorted.get(sorted.size() / 2);
        long p99 = sorted.get((int) Math.ceil(sorted.size() * 0.99) - 1);
        long max = sorted.get(sorted.size() - 1);

        report(
                """

                seek latency over %d random timestamps
                  p50 : %.2f ms
                  p99 : %.2f ms
                  max : %.2f ms
                  mean messages replayed per seek : %d  (snapshot interval %,d)
                """
                        .formatted(
                                SEEK_SAMPLES,
                                p50 / 1e6,
                                p99 / 1e6,
                                max / 1e6,
                                totalReplayed / SEEK_SAMPLES,
                                SNAPSHOT_INTERVAL));

        assertThat(p99 / 1e6).as("p99 seek latency in ms").isLessThan(50.0);
    }

    @Test
    void seekingToTheSessionOpenReturnsTheOpeningBook() {
        SeekService.Seek seek = seekService.seekTo(
                SESSION.symbol(), SESSION.sessionDate(), fromFile.get(0).timestampNanos());

        assertThat(seek.seq()).isEqualTo(1L);
        assertThat(seek.messagesReplayed()).isZero();
        assertThat(BookImageCodec.encode(seek.book().image())).isEqualTo(openingImage);
    }

    @Test
    void seekingToTheSessionCloseReplaysTheWholeDay() {
        long lastNanos = fromFile.get(fromFile.size() - 1).timestampNanos();

        SeekService.Seek seek = seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), lastNanos);

        assertThat(seek.seq()).isEqualTo(400_391L);
        assertThat(BookImageCodec.encode(seek.book().image())).isEqualTo(replayFromFileTo(400_391L));
    }

    /**
     * A timestamp shared by several messages resolves past all of them. Stopping mid-tie would make
     * the answer depend on file order in a way no caller could predict.
     */
    @Test
    void seekingToARepeatedTimestampIncludesEveryMessageAtIt() {
        long repeated = -1;
        long expectedSeq = -1;
        for (int i = 1; i < fromFile.size(); i++) {
            if (fromFile.get(i).timestampNanos() == fromFile.get(i - 1).timestampNanos()) {
                repeated = fromFile.get(i).timestampNanos();
                break;
            }
        }
        assertThat(repeated).as("the sample must contain a repeated timestamp").isNotEqualTo(-1L);
        for (SessionMessage message : fromFile) {
            if (message.timestampNanos() == repeated) {
                expectedSeq = message.seq();
            }
        }

        SeekService.Seek seek = seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), repeated);

        assertThat(seek.seq()).isEqualTo(expectedSeq);
    }

    /** Replays the session from its opening book up to and including {@code seq}, from the files. */
    private byte[] replayFromFileTo(long seq) {
        OrderBook book = OrderBook.restore(BookImageCodec.decode(openingImage));
        for (SessionMessage message : fromFile) {
            if (message.seq() <= 1) {
                continue;
            }
            if (message.seq() > seq) {
                break;
            }
            SessionReplay.apply(book, message);
        }
        return BookImageCodec.encode(book.image());
    }

    /**
     * Measured numbers belong in the build log, not only in an assertion. This is a test, not the
     * pure core, so writing to stdout is allowed here and nowhere under {@code book}.
     */
    @SuppressWarnings("java:S106")
    private static void report(String text) {
        System.out.println(text);
    }
}
