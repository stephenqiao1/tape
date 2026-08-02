package dev.tape.engine.service;

import dev.tape.engine.adapter.BookImageCodec;
import dev.tape.engine.book.BookDelta;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.observability.TapeObservation;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorPipeline;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.MarketEvent;
import dev.tape.engine.surveillance.SurveillanceConfig;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Batch mode: replay a whole stored session past the detectors and write what they find.
 *
 * <p>The same {@link DetectorPipeline} the live replay uses, over the same {@link SessionReplay}
 * step the snapshots and seeks use. That is the point -- a batch scan that reconstructed the book
 * its own way could be self-consistently wrong, and the alert table would disagree with the viewer
 * with no way to say which was right.
 *
 * <p>Deterministic end to end: the pipeline has no clock and no randomness, messages arrive in seq
 * order, and the store replaces a session's alerts wholesale. Scanning the same session twice
 * leaves the table byte for byte identical.
 *
 * <h2>Bounds</h2>
 *
 * <p>Messages are paged, so memory does not track session length. Alerts are accumulated in full
 * before writing -- a session produces hundreds, and holding them lets the write be one
 * transaction rather than a partial result that a failure could leave behind.
 */
public final class SurveillanceScanner {

    /** Messages per round trip. Matches SnapshotBuilder; bounds memory regardless of session size. */
    private static final int PAGE_SIZE = 20_000;

    private final MessageStore messages;
    private final SnapshotStore snapshots;
    private final AlertStore alerts;
    private final SurveillanceConfig config;
    private final ObservationRegistry observations;

    /** Unobserved. What tests build. */
    public SurveillanceScanner(
            MessageStore messages, SnapshotStore snapshots, AlertStore alerts, SurveillanceConfig config) {
        this(messages, snapshots, alerts, config, ObservationRegistry.NOOP);
    }

    public SurveillanceScanner(
            MessageStore messages,
            SnapshotStore snapshots,
            AlertStore alerts,
            SurveillanceConfig config,
            ObservationRegistry observations) {
        this.messages = messages;
        this.snapshots = snapshots;
        this.alerts = alerts;
        this.config = config;
        this.observations = observations;
    }

    /** What a scan did, for a CLI or a test to report. */
    public record Result(long messagesScanned, List<Alert> alerts, Map<DetectorType, Integer> countByType) {

        public Result {
            alerts = List.copyOf(alerts);
            countByType = Map.copyOf(countByType);
        }

        public int total() {
            return alerts.size();
        }
    }

    /**
     * Scans the session and replaces its alerts.
     *
     * @throws IllegalStateException if the session has no opening snapshot, which means it was
     *     never ingested or was ingested by a build that did not write one. Scanning from an empty
     *     book would produce alerts about a market that did not exist.
     */
    public Result scan(SessionRef session) {
        Result result = detect(session);
        alerts.replaceSession(session, result.alerts());
        return result;
    }

    /**
     * Runs the detectors without writing anything.
     *
     * <p>Split out so a test can assert on what a scan finds without needing a store, and so a
     * dry run is possible before anything replaces a session's alerts.
     */
    public Result detect(SessionRef session) {
        // The span covers the whole pass: paging messages, replaying the book, and running every
        // detector over it. Splitting it per detector would be a span per rule per session and
        // would say less -- the number anybody wants is how long a scan takes.
        return TapeObservation.observe(
                observations, TapeObservation.DETECT, session.symbol(), () -> runDetectors(session));
    }

    private Result runDetectors(SessionRef session) {
        Optional<StoredSnapshot> anchor = snapshots.latestAtOrBefore(session, 1L);
        if (anchor.isEmpty()) {
            throw new IllegalStateException("no opening snapshot for " + session
                    + "; ingest writes one at seq 1, so this session was never loaded");
        }
        StoredSnapshot opening = anchor.get();
        OrderBook book = OrderBook.restore(BookImageCodec.decode(opening.image()));

        DetectorPipeline pipeline = new DetectorPipeline(config);
        List<Alert> found = new ArrayList<>();

        long scanned = 0;
        long lastSeq = opening.seq();
        long lastTimestampNanos = opening.timestampNanos();
        long cursor = opening.seq();

        while (true) {
            List<SessionMessage> page = messages.range(session, cursor, cursor + PAGE_SIZE);
            if (page.isEmpty()) {
                break;
            }
            for (SessionMessage message : page) {
                Long bidBefore = book.bestBidTicks();
                Long askBefore = book.bestAskTicks();
                BookDelta delta = SessionReplay.applyAndReport(book, message);
                MarketEvent event = new MarketEvent(
                        message.message(), delta, bidBefore, askBefore, book.bestBidTicks(), book.bestAskTicks());
                pipeline.observe(event, found::add);
                scanned++;
                lastSeq = message.seq();
                lastTimestampNanos = message.timestampNanos();
            }
            cursor = page.get(page.size() - 1).seq();
        }

        // Rules that can only be decided once there are no more minutes.
        pipeline.sessionEnded(lastSeq, lastTimestampNanos, found::add);

        Map<DetectorType, Integer> counts = new EnumMap<>(DetectorType.class);
        for (DetectorType type : DetectorType.values()) {
            counts.put(type, 0);
        }
        for (Alert alert : found) {
            counts.merge(alert.type(), 1, Integer::sum);
        }
        return new Result(scanned, found, counts);
    }
}
