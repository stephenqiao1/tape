package dev.tape.engine.cli;

import dev.tape.engine.adapter.BookImageCodec;
import dev.tape.engine.adapter.LobsterSessionReader;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.observability.TapeObservation;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.service.SessionReplay;
import dev.tape.engine.service.SnapshotBuilder;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Loads a LOBSTER session into the database and builds its snapshots.
 *
 * <p>Profile-gated so it cannot fire during a normal boot: this writes hundreds of thousands of
 * rows, and an ingest that runs because someone started the web app is a bad afternoon.
 *
 * <pre>{@code
 * ./gradlew bootRun --args='--spring.profiles.active=load \
 *   --tape.load.messages=../../data/raw/nasdaq/AAPL/2012-06-21/..._message_10.csv \
 *   --tape.load.orderbook=../../data/raw/nasdaq/AAPL/2012-06-21/..._orderbook_10.csv \
 *   --tape.load.symbol=AAPL --tape.load.date=2012-06-21'
 * }</pre>
 */
@Component
@Profile("load")
public class LoadRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LoadRunner.class);

    private final MessageStore messages;
    private final SnapshotStore snapshots;
    private final Path messageCsv;
    private final Path orderbookCsv;
    private final String symbol;
    private final LocalDate sessionDate;
    private final int depth;
    private final int snapshotInterval;
    private final ObservationRegistry observations;

    public LoadRunner(
            MessageStore messages,
            SnapshotStore snapshots,
            ObservationRegistry observations,
            @Value("${tape.load.messages}") Path messageCsv,
            @Value("${tape.load.orderbook}") Path orderbookCsv,
            @Value("${tape.load.symbol}") String symbol,
            @Value("${tape.load.date}") String sessionDate,
            @Value("${tape.load.depth:10}") int depth,
            @Value("${tape.snapshot.interval:10000}") int snapshotInterval) {
        this.messages = messages;
        this.snapshots = snapshots;
        this.observations = observations;
        this.messageCsv = messageCsv;
        this.orderbookCsv = orderbookCsv;
        this.symbol = symbol;
        this.sessionDate = LocalDate.parse(sessionDate);
        this.depth = depth;
        this.snapshotInterval = snapshotInterval;
    }

    /**
     * Ingest, as one trace.
     *
     * <p>Two children under one parent, because the two halves fail and slow down for different
     * reasons: the COPY stream is bound by the database, and the snapshot pass is bound by how fast
     * the book core replays. A single span over both would average them into a number that
     * describes neither.
     *
     * <p>Started and stopped by hand rather than through {@code Observation.observe}, because that
     * helper takes a {@code Runnable} and this method throws. The scope is what makes the two child
     * observations attach to this one rather than becoming roots of their own.
     */
    // The scope is opened for its side effect -- it is what puts this observation in scope for the
    // children -- so there is nothing to reference inside the block. Narrowest possible suppression.
    @SuppressWarnings("try")
    @Override
    public void run(ApplicationArguments args) throws Exception {
        Observation ingest = Observation.createNotStarted(TapeObservation.INGEST, observations)
                .lowCardinalityKeyValue(TapeObservation.SYMBOL, symbol)
                .start();
        try (Observation.Scope ignored = ingest.openScope()) {
            load();
        } catch (Exception | Error e) {
            ingest.error(e);
            throw e;
        } finally {
            ingest.stop();
        }
    }

    private void load() throws Exception {
        for (Path file : new Path[] {messageCsv, orderbookCsv}) {
            if (!Files.isReadable(file)) {
                throw new IllegalArgumentException(
                        "cannot read " + file.toAbsolutePath() + " -- run scripts/fetch-data.sh first");
            }
        }
        SessionRef session = new SessionRef(symbol, sessionDate);

        Observation messageRows = Observation.createNotStarted(TapeObservation.INGEST_MESSAGES, observations)
                .lowCardinalityKeyValue(TapeObservation.SYMBOL, symbol)
                .start();
        long ingestNanos;
        long rows;
        try (LobsterSessionReader reader = new LobsterSessionReader(messageCsv, orderbookCsv, depth)) {
            AnchorCapturingIterator anchored = new AnchorCapturingIterator(reader);
            long started = System.nanoTime();
            rows = messages.ingest(session, anchored);
            ingestNanos = System.nanoTime() - started;

            OrderBook opening = reader.openingBook(anchored.first().message());
            // SessionReplay, not book.apply: message 1 carries a window edge like any other, and
            // the anchor has to be the state every later replay would have produced. Applying the
            // message without re-anchoring here would leave the anchor one step out of step with
            // every snapshot built on top of it.
            SessionReplay.apply(opening, anchored.first());
            snapshots.save(
                    session,
                    new StoredSnapshot(
                            anchored.first().seq(),
                            anchored.first().timestampNanos(),
                            BookImageCodec.FORMAT_VERSION,
                            opening.restingOrderCount(),
                            BookImageCodec.encode(opening.image())));
        } catch (Exception | Error e) {
            messageRows.error(e);
            throw e;
        } finally {
            messageRows.stop();
        }

        log.info(
                "ingested {} messages for {} in {} -- {} rows/sec via COPY",
                rows,
                session,
                Duration.ofNanos(ingestNanos),
                perSecond(rows, ingestNanos));

        long snapshotStarted = System.nanoTime();
        SnapshotBuilder.Result built = TapeObservation.observe(
                observations, TapeObservation.INGEST_SNAPSHOTS, symbol, () -> new SnapshotBuilder(
                                messages, snapshots, snapshotInterval)
                        .build(session));
        long snapshotNanos = System.nanoTime() - snapshotStarted;

        log.info(
                "built {} snapshots every {} messages for {} in {} -- {} messages/sec, {} bytes of images"
                        + " ({} bytes each on average)",
                built.snapshotsWritten(),
                snapshotInterval,
                session,
                Duration.ofNanos(snapshotNanos),
                perSecond(built.messagesReplayed(), snapshotNanos),
                built.imageBytes(),
                built.snapshotsWritten() == 0 ? 0 : built.imageBytes() / built.snapshotsWritten());
    }

    private static long perSecond(long count, long nanos) {
        return nanos == 0 ? 0 : Math.round(count * 1_000_000_000.0 / nanos);
    }

    /**
     * Passes messages through to COPY while keeping hold of the first one.
     *
     * <p>The opening book needs message 1 to undo it, but the ingest must not buffer the session to
     * find it. One reference is all that is retained.
     */
    private static final class AnchorCapturingIterator implements java.util.Iterator<SessionMessage> {

        private final java.util.Iterator<SessionMessage> delegate;
        private SessionMessage first;

        AnchorCapturingIterator(java.util.Iterator<SessionMessage> delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public SessionMessage next() {
            SessionMessage message = delegate.next();
            if (first == null) {
                first = message;
            }
            return message;
        }

        SessionMessage first() {
            if (first == null) {
                throw new IllegalStateException("the session was empty; nothing to anchor on");
            }
            return first;
        }
    }
}
