package dev.tape.engine.replay;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.ReplayAnchor;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.port.Clock;
import dev.tape.engine.port.ReplaySource;
import dev.tape.engine.service.SessionReplay;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.DetectorPipeline;
import dev.tape.engine.surveillance.MarketEvent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One playback of one session: a clock, a position, a speed, and a state machine.
 *
 * <p>The engine behind {@code /ws/replay/{symbol}/{date}}. It owns no threads, no sockets and no
 * timers. Something outside calls {@link #tick()} on a cadence and delivers the {@link Frame}s it
 * returns; that inversion is what makes a test able to run sixty seconds of session time in a
 * microsecond and assert the frame count exactly.
 *
 * <h2>How the position moves</h2>
 *
 * <p>Position is recomputed from an anchor every tick rather than accumulated:
 *
 * <pre>{@code
 * position = anchorSession + (clock.nanoTime() - anchorWall) * speed
 * }</pre>
 *
 * <p>The anchor is reset on play, seek and speed change. Accumulating {@code += tickInterval *
 * speed} instead would make the position a function of how punctually a scheduler fired, and two
 * runs of the same replay would end up in different places. This way the position is a function of
 * elapsed time alone, and a late tick catches up by itself.
 *
 * <h2>Coalescing</h2>
 *
 * <p>At 1000x a tick spans fifty seconds of session time. Emitting a frame per message would send
 * tens of thousands of frames in 50 ms, nearly all of them describing states that were superseded
 * before they left the process. So a tick applies every message in its window and then emits
 * <em>one</em> {@link DeltaFrame} holding the difference between the top-N book before and after --
 * at most {@code 4 * depth} entries, whatever the message count -- per side, up to {@code depth}
 * levels that changed and up to {@code depth} that left the view. Trades cannot be coalesced (two
 * prints at one price are two facts) so they are capped instead, and the cap is reported.
 *
 * <p>Per-tick work is bounded by {@link ReplayConfig#maxMessagesPerTick()}. When the budget binds
 * the replay does not try to catch up: it advances as far as it got, re-anchors, and reports
 * {@link StateFrame#lagging()}. A replay that fell behind and then sprinted would show a client
 * time it never rendered.
 *
 * <h2>Threading</h2>
 *
 * <p>Single-writer, no locks, no volatile fields, no concurrent collections. Every method must be
 * called from one thread. Commands from HTTP threads reach it as queued {@link ReplayCommand}
 * values applied through {@link #execute} on that same thread -- see
 * {@code dev.tape.engine.transport.ReplayRunner}.
 */
public final class ReplaySession {

    private final String sessionId;
    private final SessionRef ref;
    private final ReplaySource source;
    private final Clock clock;
    private final ReplayConfig config;

    /**
     * The same five rules the batch scan runs, over the messages this replay applies.
     *
     * <p>Live output, so a viewer sees a pattern flagged as it happens rather than only in a table
     * afterwards. It is the same {@link DetectorPipeline} class over the same {@link SessionReplay}
     * step, so a live alert and a batch alert about the same messages are the same alert.
     *
     * <p><b>A seek resets it.</b> Detectors carry history -- a ladder placed before the seek target
     * is not in memory afterwards -- so rules needing history will not fire until they have seen
     * enough messages again. The alert markers on the scrub bar come from the batch scan for
     * exactly this reason: only a scan that started at the open has seen the whole session.
     */
    private final DetectorPipeline detectors;

    private OrderBook book;
    private PlaybackState state = PlaybackState.STOPPED;
    private double speed = 1.0;
    private long positionNanos;
    private long seq;
    private boolean opened;

    /** Wall/session anchor; see the class note on how the position moves. */
    private long anchorWallNanos;

    private long anchorSessionNanos;

    private long frameSeq;
    private long tickCount;
    private long messagesReplayed;
    private boolean lagging;

    /**
     * The top-N book as the client last saw it. A delta is the difference from this, not from the
     * previous tick, so a tick whose frame was dropped is not silently skipped over: the next
     * frame after a resync is a snapshot, and this is reset to it.
     */
    private List<BookLevel> sentBids = List.of();

    private List<BookLevel> sentAsks = List.of();

    /** Set by the transport when a client fell behind. Turns the next delta into a snapshot. */
    private boolean resyncRequested;

    private long droppedFrames;

    /** Throughput window, reset every time a STATE frame reports it. */
    private long windowStartWallNanos;

    private long windowMessages;
    private long messagesPerSecond;

    /**
     * @param sessionId minted by the caller. Not generated here: this class has no randomness, for
     *     the same reason the book core has none.
     */
    public ReplaySession(
            String sessionId,
            SessionRef ref,
            ReplaySource source,
            Clock clock,
            ReplayConfig config,
            dev.tape.engine.surveillance.SurveillanceConfig surveillance,
            double speed) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.ref = Objects.requireNonNull(ref, "ref");
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = Objects.requireNonNull(config, "config");
        this.detectors = new DetectorPipeline(Objects.requireNonNull(surveillance, "surveillance"));
        this.speed = config.requireSpeedInRange(speed);
    }

    public String sessionId() {
        return sessionId;
    }

    public ReplayConfig config() {
        return config;
    }

    public PlaybackState state() {
        return state;
    }

    public long positionNanos() {
        return positionNanos;
    }

    public double speed() {
        return speed;
    }

    /**
     * Positions at the start of the session and returns the opening frames: a full book, then the
     * state that tells the client its session id.
     *
     * @throws IllegalStateException if called twice.
     */
    public List<Frame> open() {
        if (opened) {
            throw new IllegalStateException("replay " + sessionId + " is already open");
        }
        opened = true;
        ReplayAnchor anchor = source.open();
        book = anchor.book();
        seq = anchor.seq();
        positionNanos = anchor.timestampNanos();
        reanchor(clock.nanoTime());
        windowStartWallNanos = anchorWallNanos;

        List<Frame> out = new ArrayList<>(2);
        out.add(snapshotFrame());
        out.add(stateFrame());
        return out;
    }

    /** Applies a queued command and returns the frames acknowledging it. */
    public List<Frame> execute(ReplayCommand command) {
        requireOpen();
        return switch (command) {
            case ReplayCommand.Play ignored -> play();
            case ReplayCommand.Pause ignored -> pause();
            case ReplayCommand.Seek seek -> seek(seek.timestampNanos());
            case ReplayCommand.SetSpeed set -> setSpeed(set.speed());
            case ReplayCommand.Step step -> step(step.messages());
        };
    }

    /** Starts or resumes playback. Always acknowledges with a STATE frame, even if already playing. */
    public List<Frame> play() {
        requireOpen();
        if (state != PlaybackState.PLAYING) {
            state = PlaybackState.PLAYING;
            reanchor(clock.nanoTime());
        }
        return List.of(stateFrame());
    }

    /** Holds the replay where it is. A no-op on a replay that has reached the end of the session. */
    public List<Frame> pause() {
        requireOpen();
        if (state == PlaybackState.PLAYING) {
            state = PlaybackState.PAUSED;
        }
        return List.of(stateFrame());
    }

    /**
     * Jumps to {@code timestampNanos}, clamped to the session's bounds, and re-reads the book from
     * the store. Emits a full {@link SnapshotFrame}: a client cannot patch its way across a seek,
     * least of all a backward one.
     *
     * <p>Playback state and speed are untouched -- seeking while playing keeps playing.
     */
    public List<Frame> seek(long timestampNanos) {
        requireOpen();
        long target = Math.clamp(timestampNanos, source.firstTimestampNanos(), source.lastTimestampNanos());
        ReplayAnchor anchor = source.at(target);
        book = anchor.book();
        seq = anchor.seq();
        positionNanos = anchor.timestampNanos();
        lagging = false;
        // The book just jumped; anything the detectors remember describes a different moment.
        detectors.reset();
        reanchor(clock.nanoTime());

        List<Frame> out = new ArrayList<>(2);
        out.add(snapshotFrame());
        out.add(stateFrame());
        return out;
    }

    /**
     * Changes the playback rate from the current position.
     *
     * @throws IllegalArgumentException if outside {@link ReplayConfig}'s range. Not clamped: a
     *     client that asked for 5000x and silently got 1000x would draw a scrubber that never
     *     matches.
     */
    public List<Frame> setSpeed(double newSpeed) {
        requireOpen();
        this.speed = config.requireSpeedInRange(newSpeed);
        reanchor(clock.nanoTime());
        return List.of(stateFrame());
    }

    /**
     * Applies exactly {@code messages} messages regardless of the clock and pauses.
     *
     * <p>Capped at {@link ReplayConfig#maxMessagesPerTick()} for the same reason a tick is: it is
     * the only bound on how much this call reads. A step of a million would otherwise be a way to
     * ask for the whole session in one buffer.
     */
    public List<Frame> step(int messages) {
        requireOpen();
        if (messages < 1) {
            throw new IllegalArgumentException("step must advance at least one message, got: " + messages);
        }
        state = PlaybackState.PAUSED;
        List<SessionMessage> batch = source.next(Math.min(messages, config.maxMessagesPerTick()));

        List<Frame> out = new ArrayList<>(3);
        applyAndEmit(batch, out);
        out.add(stateFrame());
        reanchor(clock.nanoTime());
        return out;
    }

    /**
     * Advances by the wall time elapsed since the anchor, times the speed, and emits.
     *
     * <p>Returns an empty list far more often than not: a paused replay between STATE frames, or a
     * playing replay through a stretch of session where no top-N level moved and nothing traded,
     * has nothing to say. Emitting a frame per tick regardless would be 20 frames a second of
     * noise.
     */
    public List<Frame> tick() {
        requireOpen();
        tickCount++;
        List<Frame> out = new ArrayList<>(3);

        if (state == PlaybackState.PLAYING) {
            long wallNow = clock.nanoTime();
            long end = source.lastTimestampNanos();
            long target = anchorSessionNanos + scale(wallNow - anchorWallNanos, speed);
            boolean reachedEnd = target >= end;
            if (reachedEnd) {
                target = end;
            }

            List<SessionMessage> batch = source.next(target, config.maxMessagesPerTick());
            // A full batch is how the source says "there may be more". Take that as falling
            // behind rather than as having arrived: the position is only as far as we read.
            lagging = batch.size() >= config.maxMessagesPerTick();

            // The position moves before the frames are minted, not after. Every frame this tick
            // describes the book *after* the batch, so it must be stamped with where that book
            // stands -- stamping it with where the tick started would put a client's clock one
            // tick behind its own book.
            if (lagging) {
                positionNanos =
                        Math.max(positionNanos, batch.get(batch.size() - 1).timestampNanos());
                reanchor(wallNow);
            } else {
                positionNanos = target;
            }
            applyAndEmit(batch, out);

            if (reachedEnd && !lagging) {
                // Everything up to the last message has been applied; there is nothing further
                // to play. STOPPED rather than PAUSED: nobody chose this.
                state = PlaybackState.STOPPED;
                out.add(stateFrame());
                return out;
            }
        } else if (resyncRequested) {
            // A paused or stopped replay still owes a client that fell behind a correct book.
            // It is not going to move again on its own, so waiting for the next batch would
            // leave that client stale until somebody pressed play.
            out.add(snapshotFrame());
        }

        if (tickCount % config.stateIntervalTicks() == 0) {
            out.add(stateFrame());
        }
        return out;
    }

    /**
     * Records that the transport discarded {@code count} frames for this connection because the
     * client was not reading them fast enough. Reported in the next {@link StateFrame}.
     *
     * <p>Called on the tick thread, from the same delivery loop that consumes {@link #tick()}, so
     * there is no cross-thread state here.
     */
    public void recordDroppedFrames(long count) {
        if (count < 0) {
            throw new IllegalArgumentException("dropped frame count must not be negative, got: " + count);
        }
        droppedFrames += count;
    }

    /**
     * Asks that the next frame be a full {@link SnapshotFrame} rather than a delta.
     *
     * <p>The client's book is stale -- frames it needed were discarded -- so an incremental update
     * would be applied to the wrong base. Resynchronising is the whole reason dropping deltas is
     * safe.
     */
    public void requestResync() {
        resyncRequested = true;
    }

    /** Releases the underlying source. The session is unusable afterwards. */
    public void close() {
        source.close();
    }

    /**
     * Applies a batch, then emits the coalesced book change and the tape for it.
     *
     * <p>One book diff for the whole batch, not one per message -- that is the coalescing.
     */
    private void applyAndEmit(List<SessionMessage> batch, List<Frame> out) {
        if (batch.isEmpty()) {
            // Still honour a pending resync: a client whose frames were dropped must not wait for
            // the market to move again before its book is correct.
            if (resyncRequested) {
                out.add(snapshotFrame());
            }
            return;
        }

        // A deque, so honouring the cap costs O(1) per print rather than shifting an array
        // 500 places on every trade of a 50,000-message tick.
        ArrayDeque<TradePrint> prints = new ArrayDeque<>();
        List<Alert> raised = new ArrayList<>();
        int omitted = 0;
        for (SessionMessage sessionMessage : batch) {
            Long bidBefore = book.bestBidTicks();
            Long askBefore = book.bestAskTicks();
            dev.tape.engine.book.BookDelta bookDelta = SessionReplay.applyAndReport(book, sessionMessage);
            detectors.observe(
                    new MarketEvent(
                            sessionMessage.message(),
                            bookDelta,
                            bidBefore,
                            askBefore,
                            book.bestBidTicks(),
                            book.bestAskTicks()),
                    raised::add);
            MarketMessage message = sessionMessage.message();
            seq = message.seq();
            switch (message.type()) {
                case VISIBLE_EXECUTION, HIDDEN_EXECUTION -> {
                    if (prints.size() == config.maxTradesPerFrame()) {
                        // Keep the freshest prints: a tape shows the present. The count of what
                        // was dropped rides in the frame, never silently.
                        prints.removeFirst();
                        omitted++;
                    }
                    prints.addLast(printOf(message));
                }
                default -> {
                    // Adds, cancels and deletes move levels, which the book diff below reports.
                }
            }
        }
        messagesReplayed += batch.size();
        windowMessages += batch.size();

        BookSnapshot now = book.snapshot(config.depth());
        if (resyncRequested) {
            // The snapshot already includes this batch, so the delta it replaces is redundant.
            out.add(snapshotFrame(now));
        } else {
            List<LevelUpdate> changes = diff(now);
            if (!changes.isEmpty()) {
                sentBids = now.bids();
                sentAsks = now.asks();
                out.add(new DeltaFrame(nextFrameSeq(), positionNanos, seq, batch.size(), changes));
            }
        }
        if (!prints.isEmpty()) {
            out.add(new TradesFrame(nextFrameSeq(), positionNanos, new ArrayList<>(prints), omitted));
        }
        for (Alert alert : raised) {
            out.add(new AlertFrame(
                    nextFrameSeq(),
                    positionNanos,
                    alert.seqStart(),
                    alert.type().wireName(),
                    alert.severity(),
                    alert.summary()));
        }
    }

    /**
     * A print from an execution message.
     *
     * <p>LOBSTER's direction column names the <em>resting</em> order, so the aggressor traded the
     * other way. Flipping it here rather than at every consumer is deliberate: it is the single
     * most misread field in this data, and a client should not have to know that.
     */
    private static TradePrint printOf(MarketMessage message) {
        Side aggressor = message.side() == Side.BUY ? Side.SELL : Side.BUY;
        return new TradePrint(
                message.seq(),
                message.timestampNanos(),
                message.priceTicks(),
                message.shares(),
                aggressor,
                message.type() == EventType.HIDDEN_EXECUTION);
    }

    private SnapshotFrame snapshotFrame() {
        return snapshotFrame(book.snapshot(config.depth()));
    }

    private SnapshotFrame snapshotFrame(BookSnapshot snapshot) {
        resyncRequested = false;
        sentBids = snapshot.bids();
        sentAsks = snapshot.asks();
        return new SnapshotFrame(nextFrameSeq(), positionNanos, seq, config.depth(), snapshot.bids(), snapshot.asks());
    }

    private StateFrame stateFrame() {
        long wallNow = clock.nanoTime();
        long elapsed = wallNow - windowStartWallNanos;
        if (elapsed > 0) {
            // Rate over the window since the last STATE frame. A double for the division only:
            // the result is a count per second, not money.
            messagesPerSecond = Math.round(windowMessages * 1_000_000_000.0 / elapsed);
            windowStartWallNanos = wallNow;
            windowMessages = 0;
        }
        return new StateFrame(
                nextFrameSeq(),
                positionNanos,
                sessionId,
                ref.symbol(),
                ref.sessionDate(),
                state,
                speed,
                positionNanos,
                source.firstTimestampNanos(),
                source.lastTimestampNanos(),
                seq,
                messagesReplayed,
                messagesPerSecond,
                droppedFrames,
                lagging,
                config.tickIntervalNanos(),
                config.depth());
    }

    /**
     * The top-N levels that differ from what the client last saw.
     *
     * <p>A diff of the rendered view, not an accumulation of per-message changes. A windowed
     * extract re-anchors its deepest visible level from information the messages do not carry, so
     * a delta built from messages alone would drift at that edge; a diff of the view cannot,
     * because the view is what the client is drawing.
     */
    private List<LevelUpdate> diff(BookSnapshot now) {
        List<LevelUpdate> changes = new ArrayList<>();
        diffSide(Side.BUY, sentBids, now.bids(), changes);
        diffSide(Side.SELL, sentAsks, now.asks(), changes);
        return changes;
    }

    private static void diffSide(Side side, List<BookLevel> before, List<BookLevel> after, List<LevelUpdate> out) {
        // LinkedHashMap, not HashMap: what is left over after the walk is emitted in iteration
        // order, and that order has to be the book's, not a hash's. AGENTS.md §1.
        Map<Long, Long> previous = new LinkedHashMap<>();
        for (BookLevel level : before) {
            previous.put(level.priceTicks(), level.shares());
        }
        for (BookLevel level : after) {
            Long was = previous.remove(level.priceTicks());
            if (was == null || was != level.shares()) {
                out.add(new LevelUpdate(side, level.priceTicks(), level.shares()));
            }
        }
        // Anything still here left the client's view -- emptied, or pushed out by better prices.
        for (Map.Entry<Long, Long> gone : previous.entrySet()) {
            out.add(new LevelUpdate(side, gone.getKey(), 0L));
        }
    }

    /**
     * Session nanoseconds for {@code wallNanos} of wall time at {@code speed}.
     *
     * <p>{@code double} is exact for integers below 2^53, which is 104 days of nanoseconds; a
     * trading session is six and a half hours and the target is clamped to its end regardless.
     */
    private static long scale(long wallNanos, double speed) {
        return wallNanos <= 0 ? 0L : Math.round(wallNanos * speed);
    }

    private void reanchor(long wallNanos) {
        anchorWallNanos = wallNanos;
        anchorSessionNanos = positionNanos;
    }

    private long nextFrameSeq() {
        return ++frameSeq;
    }

    private void requireOpen() {
        if (!opened) {
            throw new IllegalStateException("replay " + sessionId + " has not been opened");
        }
    }
}
