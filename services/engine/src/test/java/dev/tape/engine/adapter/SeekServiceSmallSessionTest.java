package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.service.SeekService;
import dev.tape.engine.service.SessionReplay;
import dev.tape.engine.service.SnapshotBuilder;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Random;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The same seek paths as {@link SeekServiceTest}, on the committed 1000-row golden slice.
 *
 * <p>This is the one CI runs: {@code data/} is gitignored, so the full-day test is local-only and
 * something has to keep ingest, snapshot building and seeking honest on every push.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SeekServiceSmallSessionTest {

    private static final String MESSAGES = "/golden/lobster/aapl-2012-06-21/message_first_1000.csv";
    private static final String ORDERBOOK = "/golden/lobster/aapl-2012-06-21/orderbook_first_1000.csv";

    private static final SessionRef SESSION = new SessionRef("AAPL", LocalDate.of(2012, 6, 21));
    private static final int DEPTH = 10;
    /** Deliberately small, so 1000 messages still produce several snapshots to seek between. */
    private static final int SNAPSHOT_INTERVAL = 100;

    private SeekService seekService;
    private SnapshotStore snapshots;
    private List<SessionMessage> fromFile;
    private byte[] openingImage;

    private static Path resource(String name) throws Exception {
        return Path.of(
                Objects.requireNonNull(SeekServiceSmallSessionTest.class.getResource(name), "missing fixture: " + name)
                        .toURI());
    }

    @BeforeAll
    void loadAndBuild() throws Exception {
        DataSource dataSource = TimescaleContainer.freshDatabase("seekservicesmallsessiontest");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        MessageStore messages = new PostgresMessageStore(dataSource);
        snapshots = new PostgresSnapshotStore(dataSource);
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

        assertThat(messages.ingest(SESSION, fromFile.iterator())).isEqualTo(1000L);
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

    @Test
    void writesASnapshotEveryIntervalPlusOneAtTheEnd() {
        // 999 messages after the anchor at interval 100 gives nine boundaries plus the tail.
        assertThat(snapshots.count(SESSION)).isEqualTo(11L);
    }

    @Test
    void seekMatchesAFullReplayAtEveryRandomTimestamp() {
        long first = fromFile.get(0).timestampNanos();
        long last = fromFile.get(fromFile.size() - 1).timestampNanos();
        Random random = new Random(20_120_621L);

        for (int sample = 0; sample < 50; sample++) {
            long target = first + Math.floorMod(random.nextLong(), last - first + 1);
            SeekService.Seek seek = seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), target);

            assertThat(BookImageCodec.encode(seek.book().image()))
                    .as("seek to %d ns (seq %d, snapshot %d)", target, seek.seq(), seek.snapshotSeq())
                    .isEqualTo(replayTo(seek.seq()));
        }
    }

    @Test
    void seekMatchesAFullReplayAtEverySingleMessage() {
        // 1000 messages is small enough to check exhaustively rather than by sampling.
        for (SessionMessage message : fromFile) {
            SeekService.Seek seek =
                    seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), message.timestampNanos());
            assertThat(BookImageCodec.encode(seek.book().image()))
                    .as("seek to seq %d", seek.seq())
                    .isEqualTo(replayTo(seek.seq()));
        }
    }

    @Test
    void seekNeverReplaysMoreThanTheSnapshotInterval() {
        long first = fromFile.get(0).timestampNanos();
        long last = fromFile.get(fromFile.size() - 1).timestampNanos();
        Random random = new Random(7L);

        for (int sample = 0; sample < 25; sample++) {
            long target = first + Math.floorMod(random.nextLong(), last - first + 1);
            SeekService.Seek seek = seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), target);

            assertThat(seek.messagesReplayed())
                    .as("a seek that replayed more than one interval would defeat the point")
                    .isLessThanOrEqualTo(SNAPSHOT_INTERVAL);
        }
    }

    @Test
    void refusesToSeekBeforeTheSessionStarts() {
        long beforeOpen = fromFile.get(0).timestampNanos() - 1;

        assertThatThrownBy(() -> seekService.seekTo(SESSION.symbol(), SESSION.sessionDate(), beforeOpen))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("no messages at or before");
    }

    @Test
    void refusesToSeekIntoASessionThatWasNeverLoaded() {
        assertThatThrownBy(() -> seekService.seekTo("MSFT", LocalDate.of(2012, 6, 21), Long.MAX_VALUE))
                .isInstanceOf(NoSuchElementException.class);
    }

    private byte[] replayTo(long seq) {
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
}
