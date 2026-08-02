package dev.tape.engine.service;

import dev.tape.engine.adapter.BookImageCodec;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.narrative.AlertComplexity;
import dev.tape.engine.narrative.CostSummary;
import dev.tape.engine.narrative.Narrative;
import dev.tape.engine.narrative.NarrativeConfig;
import dev.tape.engine.narrative.NarrativeRequest;
import dev.tape.engine.narrative.NarrativeService;
import dev.tape.engine.narrative.NarrativeStatus;
import dev.tape.engine.observability.TapeObservation;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.port.StoredNarrative;
import dev.tape.engine.port.StoredSnapshot;
import dev.tape.engine.surveillance.Alert;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Explains a session's alerts, one pass over the data.
 *
 * <p>This is the edge that the narrative package deliberately cannot be. It reads alerts, it reads
 * messages, it rebuilds the book -- and it hands the narrative layer nothing but a finished alert
 * and a photograph. Everything impure about narration lives here; nothing about narration lives in
 * {@code dev.tape.engine.surveillance}, which has already finished by the time this runs and does
 * not know this class exists.
 *
 * <h2>Why one forward pass</h2>
 *
 * <p>Each narrative wants the book as it stood when its pattern ended, and there are two ways to
 * get that: seek per alert, or replay once and photograph in passing. Replaying once is a single
 * ordered walk of the session at the same cost as a scan -- about a second on the sample day --
 * where seeking would be hundreds of independent reconstructions. It also reuses
 * {@link SessionReplay}, which is what keeps the book a narrative describes identical to the book
 * the viewer will show when the reviewer clicks the alert.
 *
 * <h2>Bounds</h2>
 *
 * <p>Messages are paged. The captured snapshots are bounded by the session's alert count -- a few
 * hundred -- each holding the configured depth per side, so the memory is a few thousand price
 * levels regardless of session length.
 */
public final class SessionNarrator {

    /** Messages per round trip. Matches the scanner; bounds memory regardless of session size. */
    private static final int PAGE_SIZE = 20_000;

    /** A book that could not be reconstructed. Rendered as "(not available)" in the prompt. */
    private static final BookSnapshot EMPTY_BOOK = new BookSnapshot(List.of(), List.of());

    private final AlertStore alerts;
    private final NarrativeStore narratives;
    private final MessageStore messages;
    private final SnapshotStore snapshots;
    private final NarrativeService narrator;
    private final NarrativeConfig config;
    private final ObservationRegistry observations;

    /** Unobserved. What tests build. */
    public SessionNarrator(
            AlertStore alerts,
            NarrativeStore narratives,
            MessageStore messages,
            SnapshotStore snapshots,
            NarrativeService narrator,
            NarrativeConfig config) {
        this(alerts, narratives, messages, snapshots, narrator, config, ObservationRegistry.NOOP);
    }

    public SessionNarrator(
            AlertStore alerts,
            NarrativeStore narratives,
            MessageStore messages,
            SnapshotStore snapshots,
            NarrativeService narrator,
            NarrativeConfig config,
            ObservationRegistry observations) {
        this.alerts = alerts;
        this.narratives = narratives;
        this.messages = messages;
        this.snapshots = snapshots;
        this.narrator = narrator;
        this.config = config;
        this.observations = observations;
    }

    /**
     * What a narration run produced.
     *
     * @param narratives one per alert, in alert id order.
     * @param cost the session's spend and the counterfactual against the frontier model.
     */
    public record Result(List<StoredNarrative> narratives, CostSummary cost) {

        public Result {
            narratives = List.copyOf(narratives);
        }
    }

    /** Narrates the session and attaches the results to their alerts. */
    public Result narrate(SessionRef session) {
        Result result = describe(session);
        narratives.attachAll(session, result.narratives());
        return result;
    }

    /**
     * Narrates without writing anything.
     *
     * <p>Split out for the same reason {@code SurveillanceScanner.detect} is: a run that spends
     * money should be previewable, and a test should be able to assert on what came back without
     * needing a database.
     */
    public Result describe(SessionRef session) {
        // The parent of every provider call this run makes. A narrate trace is the one place the
        // cache is visible as latency: a warm run is this span with no children under it.
        return TapeObservation.observe(
                observations, TapeObservation.NARRATE, session.symbol(), () -> narrateAll(session));
    }

    private Result narrateAll(SessionRef session) {
        List<StoredAlert> stored = alerts.findBySession(session);
        if (stored.isEmpty()) {
            return new Result(
                    List.of(), CostSummary.of(List.of(), config.models().complex()));
        }

        // Anything this session was told last time, so an unchanged alert is not bought twice.
        // The service takes only the generated ones and matches on the digest, so a threshold
        // change that moved the evidence produces a fresh narrative rather than a stale one.
        Map<Long, Narrative> previous = new HashMap<>();
        for (StoredNarrative earlier : narratives.findBySession(session)) {
            previous.put(earlier.alertId(), earlier.narrative());
        }
        narrator.warmCache(previous.values());

        Map<Long, BookSnapshot> books = capture(session, stored);
        List<Alert> all = stored.stream().map(StoredAlert::alert).toList();
        long overlapWindow = config.routing().overlapWindowNanos();

        List<StoredNarrative> produced = new ArrayList<>(stored.size());
        List<Narrative> forCosting = new ArrayList<>(stored.size());
        for (StoredAlert alert : stored) {
            NarrativeRequest request = new NarrativeRequest(
                    session.symbol(),
                    session.sessionDate(),
                    alert.alert(),
                    books.getOrDefault(alert.id(), EMPTY_BOOK),
                    AlertComplexity.measure(alert.alert(), all, overlapWindow));
            Narrative narrative = keepingProvenance(narrator.describe(request), previous.get(alert.id()));
            produced.add(new StoredNarrative(alert.id(), narrative));
            forCosting.add(narrative);
        }
        return new Result(produced, CostSummary.of(forCosting, config.models().complex()));
    }

    /**
     * Keeps what an alert's narrative originally cost when a re-run only reused it.
     *
     * <p>Without this, narrating the same session twice would rewrite all eighty rows from
     * {@code GENERATED} to {@code CACHED} and the dashboard would report the session as free.
     * That is true of the second <em>run</em> and false of the session: the text was paid for
     * once, the row already records what it cost, and the cache exists to avoid paying again --
     * not to erase the fact that anybody ever did.
     *
     * <p>Only when the digest matches. A hit against a <em>different</em> alert's evidence, or
     * against evidence that moved because a threshold changed, is a genuine cache hit for this
     * alert and is recorded as one.
     *
     * @param fresh what this run produced.
     * @param stored what was attached to this same alert before, or {@code null} if nothing was.
     */
    private static Narrative keepingProvenance(Narrative fresh, Narrative stored) {
        if (fresh.status() != NarrativeStatus.CACHED || stored == null) {
            return fresh;
        }
        boolean sameTextForTheSameEvidence = stored.status() == NarrativeStatus.GENERATED
                && stored.evidenceHash().equals(fresh.evidenceHash());
        return sameTextForTheSameEvidence ? stored : fresh;
    }

    /**
     * Walks the session once, photographing the book where each alert's pattern ended.
     *
     * @throws IllegalStateException if the session has no opening snapshot, which means it was
     *     never ingested. Narrating from an empty book would describe a market that did not exist.
     */
    private Map<Long, BookSnapshot> capture(SessionRef session, List<StoredAlert> stored) {
        Optional<StoredSnapshot> anchor = snapshots.latestAtOrBefore(session, 1L);
        if (anchor.isEmpty()) {
            throw new IllegalStateException("no opening snapshot for " + session
                    + "; ingest writes one at seq 1, so this session was never loaded");
        }
        StoredSnapshot opening = anchor.get();
        OrderBook book = OrderBook.restore(BookImageCodec.decode(opening.image()));

        // By the seq the pattern *ended* on, which is where the photograph is taken. The list the
        // caller holds stays in its own order; this is a sorted copy.
        List<StoredAlert> byEnd = new ArrayList<>(stored);
        byEnd.sort(Comparator.comparingLong(alert -> alert.alert().seqEnd()));

        int depth = config.prompt().bookLevels();
        Map<Long, BookSnapshot> captured = new HashMap<>();
        int next = 0;
        // Alerts that ended at or before the opening snapshot get the opening book.
        next = drain(byEnd, next, opening.seq(), book, depth, captured);

        long cursor = opening.seq();
        while (next < byEnd.size()) {
            List<SessionMessage> page = messages.range(session, cursor, cursor + PAGE_SIZE);
            if (page.isEmpty()) {
                break;
            }
            for (SessionMessage message : page) {
                SessionReplay.apply(book, message);
                if (next < byEnd.size() && byEnd.get(next).alert().seqEnd() <= message.seq()) {
                    next = drain(byEnd, next, message.seq(), book, depth, captured);
                }
            }
            cursor = page.get(page.size() - 1).seq();
        }
        return captured;
    }

    /**
     * Photographs the book for every alert that ended at or before {@code seq}.
     *
     * <p>A loop rather than a single check because several alerts can end on the same message --
     * two rules completing at once is exactly the multi-detector case the router escalates -- and
     * because the snapshot is taken once and shared, which is correct: they are looking at the
     * same instant.
     */
    private static int drain(
            List<StoredAlert> byEnd, int from, long seq, OrderBook book, int depth, Map<Long, BookSnapshot> into) {
        int next = from;
        BookSnapshot photograph = null;
        while (next < byEnd.size() && byEnd.get(next).alert().seqEnd() <= seq) {
            if (photograph == null) {
                photograph = book.snapshot(depth);
            }
            into.put(byEnd.get(next).id(), photograph);
            next++;
        }
        return next;
    }
}
