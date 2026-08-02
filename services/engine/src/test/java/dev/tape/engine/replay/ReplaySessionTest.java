package dev.tape.engine.replay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.book.BookImage;
import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.model.Side;
import dev.tape.engine.surveillance.SurveillanceConfig;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The replay engine, driven by a clock the test owns.
 *
 * <p>Every assertion here is exact. That is the return on injecting the clock: there is no "about
 * 120 frames", no timeout, no retry, and no wall-clock second spent.
 */
class ReplaySessionTest {

    private static final SessionRef REF = new SessionRef("TEST", LocalDate.of(2012, 6, 21));

    /** 12,000 messages at one per 10 ms: a two-minute session, so a one-minute test never hits the end. */
    private static final int SESSION_MESSAGES = 12_000;

    private static final long FIRST_NANOS = SyntheticSession.timestampOf(1);
    private static final long ONE_SECOND_NANOS = 1_000_000_000L;

    private final FakeClock clock = new FakeClock();

    // ---------------------------------------------------------------- frame counts

    @Test
    void sixtySecondsOfSessionTimeAtTenTimesSpeedProducesExactlyTheExpectedFrames() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);

        // 10x with a 50 ms tick advances 500 ms of session time per tick, so sixty seconds of
        // session time is exactly 120 ticks -- and six seconds of wall time that never elapse.
        List<Frame> frames = new ArrayList<>(session.open());
        frames.addAll(session.play());
        int ticks = 120;
        for (int tick = 0; tick < ticks; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            frames.addAll(session.tick());
        }

        assertThat(session.positionNanos())
                .as("position is elapsed wall time times speed, from the anchor")
                .isEqualTo(FIRST_NANOS + 60 * ONE_SECOND_NANOS);

        // One SNAPSHOT on connect. One DELTA and one TRADES per tick, because the synthetic
        // session guarantees every 500 ms window both moves a level and prints a trade. One STATE
        // on connect, one acknowledging play, and one every 20 ticks after that.
        assertThat(countOf(frames, FrameType.SNAPSHOT)).isEqualTo(1);
        assertThat(countOf(frames, FrameType.DELTA)).isEqualTo(ticks);
        assertThat(countOf(frames, FrameType.TRADES)).isEqualTo(ticks);
        assertThat(countOf(frames, FrameType.STATE)).isEqualTo(2 + ticks / config.stateIntervalTicks());
        assertThat(frames).hasSize(1 + ticks + ticks + 2 + ticks / config.stateIntervalTicks());

        // 50 messages per tick, of which 25 are executions, and none applied twice.
        StateFrame last = lastState(frames);
        assertThat(last.messagesReplayed()).isEqualTo(6_000L);
        assertThat(totalPrints(frames)).isEqualTo(3_000);
        assertThat(last.state()).isEqualTo(PlaybackState.PLAYING);
        assertThat(last.lagging()).isFalse();
    }

    @Test
    void reportsMessagesPerSecondOfWallClockTimeNotOfSessionTime() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);
        session.open();
        session.play();

        List<Frame> frames = new ArrayList<>();
        for (int tick = 0; tick < config.stateIntervalTicks(); tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            frames.addAll(session.tick());
        }

        // 20 ticks is one wall-clock second. At 10x that is ten session seconds, and the session
        // holds 100 messages per second, so 1,000 messages went by in that wall second.
        assertThat(lastState(frames).messagesPerSecond()).isEqualTo(1_000L);
    }

    @Test
    void everyFrameSequenceNumberIsStrictlyIncreasing() {
        ReplaySession session = session(ReplayConfig.defaults(), 50.0);
        List<Frame> frames = new ArrayList<>(session.open());
        frames.addAll(session.play());
        for (int tick = 0; tick < 40; tick++) {
            clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS);
            frames.addAll(session.tick());
        }
        frames.addAll(session.seek(FIRST_NANOS + 5 * ONE_SECOND_NANOS));
        for (int tick = 0; tick < 10; tick++) {
            clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS);
            frames.addAll(session.tick());
        }

        assertThat(frames).isNotEmpty();
        long previous = 0;
        for (Frame frame : frames) {
            assertThat(frame.frameSeq())
                    .as("frame sequence must not repeat or go backwards, even across a seek")
                    .isGreaterThan(previous);
            previous = frame.frameSeq();
        }
        // Produced frames are numbered without gaps; gaps only appear on a connection that
        // dropped some, which is what makes a gap a usable signal to a client.
        assertThat(previous).isEqualTo(frames.size());
    }

    // ---------------------------------------------------------------- coalescing

    @Test
    void oneTickAtAThousandTimesSpeedCoalescesFiveThousandMessagesIntoASingleDelta() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 1000.0);
        session.open();
        session.play();

        // 50 ms of wall time at 1000x is fifty seconds of session time: 5,000 messages.
        clock.advanceNanos(config.tickIntervalNanos());
        List<Frame> frames = session.tick();

        assertThat(countOf(frames, FrameType.DELTA))
                .as("a client must receive one aggregated frame per tick, not one per message")
                .isEqualTo(1);
        DeltaFrame delta = only(frames, DeltaFrame.class);
        assertThat(delta.messages()).isEqualTo(5_000);
        assertThat(delta.changes())
                .as("all 5,000 messages touched one price, so they coalesce to one entry")
                .hasSize(1);
        assertThat(delta.changes().get(0).side()).isEqualTo(Side.BUY);
        assertThat(delta.changes().get(0).priceTicks()).isEqualTo(SyntheticSession.PRICE_TICKS);
    }

    @Test
    void tradesBeyondTheFrameCapKeepTheFreshestPrintsAndReportTheRest() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 1000.0);
        session.open();
        session.play();

        clock.advanceNanos(config.tickIntervalNanos());
        TradesFrame trades = only(session.tick(), TradesFrame.class);

        // 5,000 messages, half of them executions.
        assertThat(trades.trades()).hasSize(config.maxTradesPerFrame());
        assertThat(trades.omitted()).isEqualTo(2_500 - config.maxTradesPerFrame());
        assertThat(trades.trades().get(trades.trades().size() - 1).seq())
                .as("the cap keeps the most recent prints, so the newest print survives it")
                .isEqualTo(5_000L);
    }

    @Test
    void executionsReportTheAggressorSideNotTheRestingSide() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();
        session.play();
        clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS * 20);
        TradesFrame trades = only(session.tick(), TradesFrame.class);

        // Every execution in the synthetic session hits a resting BUY limit order, which LOBSTER
        // documents as a seller-initiated trade.
        assertThat(trades.trades()).isNotEmpty();
        assertThat(trades.trades()).allSatisfy(print -> {
            assertThat(print.aggressorSide()).isEqualTo(Side.SELL);
            assertThat(print.hidden()).isFalse();
            assertThat(print.shares()).isEqualTo(SyntheticSession.EXECUTE_SHARES);
        });
    }

    @Test
    void hiddenExecutionsAppearOnTheTapeAndNeverInABookDelta() {
        // A hidden execution moves no visible level, so a client redrawing the book must not see
        // it and a client counting volume must.
        List<SessionMessage> messages = List.of(
                message(1, EventType.NEW_LIMIT_ORDER, 1, 100, 1_000_000, Side.BUY),
                message(2, EventType.HIDDEN_EXECUTION, 0, 70, 1_000_050, Side.SELL));
        ReplaySession session = openSession(messages, emptyOpeningBook(), ReplayConfig.defaults(), 1.0);
        session.open();
        session.play();

        clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS);
        List<Frame> frames = session.tick();

        assertThat(countOf(frames, FrameType.DELTA)).isZero();
        TradesFrame trades = only(frames, TradesFrame.class);
        assertThat(trades.trades()).singleElement().satisfies(print -> {
            assertThat(print.hidden()).isTrue();
            assertThat(print.shares()).isEqualTo(70);
            assertThat(print.aggressorSide()).isEqualTo(Side.BUY);
        });
    }

    // ---------------------------------------------------------------- the delta stream is lossless

    @Test
    void applyingEveryDeltaToTheOpeningSnapshotReproducesTheBookExactly() {
        ReplayConfig config = ReplayConfig.defaults();
        // 20x for 30 ticks is thirty session seconds -- well inside the two-minute session, so
        // this exercises the delta stream rather than the end of it.
        ReplaySession session = session(config, 20.0);

        ClientBook client = new ClientBook();
        session.open().forEach(client::apply);
        session.play().forEach(client::apply);
        for (int tick = 0; tick < 30; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            session.tick().forEach(client::apply);
        }

        // Ask for a fresh snapshot and compare a client that only ever saw deltas against it.
        // If a single level change had been missed, coalesced away or double-counted, this is
        // where it shows up.
        //
        // The clock deliberately does not move for this tick: it must re-state the book the
        // client has been tracking, not a book one window further on.
        session.requestResync();
        SnapshotFrame truth = only(session.tick(), SnapshotFrame.class);

        assertThat(client.bids()).isEqualTo(truth.bids());
        assertThat(client.asks()).isEqualTo(truth.asks());
    }

    @Test
    void aLevelPushedOutOfTheTopNIsReportedAsZeroShares() {
        // Depth 2, and a new best bid arrives: the third-best level is no longer in the client's
        // view, and a client holding two levels must be told to drop it.
        OrderBook opening = new OrderBook();
        opening.seedLevel(Side.BUY, 1_000_000, 300);
        opening.seedLevel(Side.BUY, 999_900, 200);
        opening.seedLevel(Side.BUY, 999_800, 100);
        opening.seedLevel(Side.SELL, 1_001_000, 400);

        List<SessionMessage> messages = List.of(
                message(1, EventType.NEW_LIMIT_ORDER, 1, 10, 999_700, Side.BUY),
                message(2, EventType.NEW_LIMIT_ORDER, 2, 50, 1_000_100, Side.BUY));
        ReplaySession session =
                openSession(messages, opening.image(), ReplayConfig.defaults().withDepth(2), 1.0);

        SnapshotFrame first = only(session.open(), SnapshotFrame.class);
        assertThat(first.bids()).containsExactly(new BookLevel(1_000_000, 300), new BookLevel(999_900, 200));

        session.play();
        clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS);
        DeltaFrame delta = only(session.tick(), DeltaFrame.class);

        assertThat(delta.changes())
                .containsExactly(new LevelUpdate(Side.BUY, 1_000_100, 50), new LevelUpdate(Side.BUY, 999_900, 0));
    }

    @Test
    void aDeltaNeverCarriesMoreThanFourEntriesPerLevelOfDepth() {
        // The worst case, constructed: a burst replaces both sides outright, so each side
        // contributes `depth` new levels *and* `depth` that left the view. That is 4 x depth, not
        // the 2 x depth it is tempting to assume -- and it is the bound a client sizes buffers on.
        OrderBook opening = new OrderBook();
        opening.seedLevel(Side.BUY, 1_000_000, 300);
        opening.seedLevel(Side.BUY, 999_900, 200);
        opening.seedLevel(Side.SELL, 1_001_000, 400);
        opening.seedLevel(Side.SELL, 1_001_100, 500);

        List<SessionMessage> messages = List.of(
                message(1, EventType.NEW_LIMIT_ORDER, 1, 10, 999_800, Side.BUY),
                message(2, EventType.NEW_LIMIT_ORDER, 2, 11, 1_000_200, Side.BUY),
                message(3, EventType.NEW_LIMIT_ORDER, 3, 12, 1_000_100, Side.BUY),
                message(4, EventType.NEW_LIMIT_ORDER, 4, 13, 1_000_800, Side.SELL),
                message(5, EventType.NEW_LIMIT_ORDER, 5, 14, 1_000_900, Side.SELL));
        int depth = 2;
        ReplaySession session =
                openSession(messages, opening.image(), ReplayConfig.defaults().withDepth(depth), 1.0);
        session.open();
        session.play();

        clock.advanceNanos(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS);
        DeltaFrame delta = only(session.tick(), DeltaFrame.class);

        assertThat(delta.changes()).hasSize(4 * depth);
        assertThat(delta.changes())
                .as("two new bids and two new asks, and the four levels they displaced")
                .containsExactly(
                        new LevelUpdate(Side.BUY, 1_000_200, 11),
                        new LevelUpdate(Side.BUY, 1_000_100, 12),
                        new LevelUpdate(Side.BUY, 1_000_000, 0),
                        new LevelUpdate(Side.BUY, 999_900, 0),
                        new LevelUpdate(Side.SELL, 1_000_800, 13),
                        new LevelUpdate(Side.SELL, 1_000_900, 14),
                        new LevelUpdate(Side.SELL, 1_001_000, 0),
                        new LevelUpdate(Side.SELL, 1_001_100, 0));
    }

    // ---------------------------------------------------------------- commands

    @Test
    void seekingBackwardsSendsAFullSnapshotAndMovesThePositionBack() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 100.0);
        session.open();
        session.play();
        for (int tick = 0; tick < 20; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            session.tick();
        }
        long before = session.positionNanos();

        long target = FIRST_NANOS + 3 * ONE_SECOND_NANOS;
        List<Frame> frames = session.seek(target);

        assertThat(before).isGreaterThan(target);
        assertThat(session.positionNanos()).isEqualTo(target);
        assertThat(frames.stream().map(Frame::type).toList()).containsExactly(FrameType.SNAPSHOT, FrameType.STATE);
        assertThat(only(frames, SnapshotFrame.class).sessionTimestampNanos()).isEqualTo(target);
        assertThat(session.state())
                .as("seeking while playing keeps playing; a scrubber drag is not a pause")
                .isEqualTo(PlaybackState.PLAYING);
    }

    @Test
    void seekingPastEitherEndClampsToTheSession() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();

        session.seek(0);
        assertThat(session.positionNanos()).isEqualTo(FIRST_NANOS);

        session.seek(Long.MAX_VALUE);
        assertThat(session.positionNanos()).isEqualTo(SyntheticSession.timestampOf(SESSION_MESSAGES));
    }

    @Test
    void steppingAdvancesExactlyThatManyMessagesAndPauses() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();
        session.play();

        List<Frame> frames = session.step(5);

        assertThat(session.state()).isEqualTo(PlaybackState.PAUSED);
        // Messages 2..6; open() already applied message 1.
        assertThat(lastState(frames).seq()).isEqualTo(6L);
        assertThat(lastState(frames).messagesReplayed()).isEqualTo(5L);
        assertThat(only(frames, DeltaFrame.class).messages()).isEqualTo(5);
    }

    @Test
    void aPausedReplayDoesNotAdvanceButStillReportsItsState() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 100.0);
        session.open();
        session.play();
        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();
        session.pause();
        long paused = session.positionNanos();

        List<Frame> frames = new ArrayList<>();
        for (int tick = 0; tick < config.stateIntervalTicks() * 2; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            frames.addAll(session.tick());
        }

        assertThat(session.positionNanos()).isEqualTo(paused);
        assertThat(countOf(frames, FrameType.DELTA)).isZero();
        assertThat(countOf(frames, FrameType.TRADES)).isZero();
        assertThat(countOf(frames, FrameType.STATE))
                .as("a paused replay still heartbeats, or a client cannot tell it from a dead socket")
                .isEqualTo(2);
    }

    @Test
    void resumingAfterAPauseDoesNotSkipTheTimeSpentPaused() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);
        session.open();
        session.play();
        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();
        long atPause = session.positionNanos();

        session.pause();
        clock.advanceNanos(ONE_SECOND_NANOS * 30);
        session.play();
        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();

        // Half a session second per tick at 10x, whatever happened while paused.
        assertThat(session.positionNanos()).isEqualTo(atPause + 500_000_000L);
    }

    @Test
    void changingSpeedTakesEffectFromWhereTheReplayIsRatherThanMovingIt() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);
        session.open();
        session.play();
        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();
        long before = session.positionNanos();

        session.setSpeed(100.0);
        assertThat(session.positionNanos()).isEqualTo(before);

        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();
        assertThat(session.positionNanos()).isEqualTo(before + 5 * ONE_SECOND_NANOS);
    }

    @Test
    void refusesASpeedOutsideTheSupportedRange() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();

        assertThatThrownBy(() -> session.setSpeed(0.05))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("speed must be between");
        assertThatThrownBy(() -> session.setSpeed(1001.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> session.setSpeed(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThat(session.speed()).isEqualTo(1.0);
    }

    @Test
    void acceptsTheSlowestAndFastestSupportedSpeeds() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();

        session.setSpeed(ReplayConfig.MIN_SPEED);
        assertThat(session.speed()).isEqualTo(0.1);
        session.setSpeed(ReplayConfig.MAX_SPEED);
        assertThat(session.speed()).isEqualTo(1000.0);
    }

    @Test
    void stopsWhenItReachesTheEndOfTheSession() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 1000.0);
        session.open();
        session.play();

        // The session is two minutes long; at 1000x that is 120 ms of wall time, so three ticks.
        List<Frame> frames = new ArrayList<>();
        for (int tick = 0; tick < 4; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            frames.addAll(session.tick());
        }

        assertThat(session.state())
                .as("reaching the end is not something the user chose, so it is STOPPED, not PAUSED")
                .isEqualTo(PlaybackState.STOPPED);
        assertThat(session.positionNanos()).isEqualTo(SyntheticSession.timestampOf(SESSION_MESSAGES));
        assertThat(lastState(frames).messagesReplayed()).isEqualTo(SESSION_MESSAGES - 1L);
    }

    // ---------------------------------------------------------------- backpressure

    @Test
    void aRequestedResyncReplacesTheNextDeltaWithAFullSnapshot() {
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);
        session.open();
        session.play();
        clock.advanceNanos(config.tickIntervalNanos());
        assertThat(countOf(session.tick(), FrameType.DELTA)).isEqualTo(1);

        session.requestResync();
        clock.advanceNanos(config.tickIntervalNanos());
        List<Frame> frames = session.tick();

        assertThat(countOf(frames, FrameType.SNAPSHOT))
                .as("a client whose frames were dropped cannot patch its way back")
                .isEqualTo(1);
        assertThat(countOf(frames, FrameType.DELTA))
                .as("the snapshot already contains this tick, so a delta beside it would double-apply")
                .isZero();
        assertThat(only(frames, SnapshotFrame.class).sessionTimestampNanos()).isEqualTo(session.positionNanos());
    }

    @Test
    void aResyncIsHonouredWhileTheReplayIsPausedRatherThanWaitingForItToMove() {
        // A client that fell behind and then paused would otherwise hold a stale book until
        // somebody pressed play -- and it has no way to know that is what it is looking at.
        ReplayConfig config = ReplayConfig.defaults();
        ReplaySession session = session(config, 10.0);
        session.open();
        session.pause();
        session.requestResync();

        clock.advanceNanos(config.tickIntervalNanos());
        assertThat(countOf(session.tick(), FrameType.SNAPSHOT)).isEqualTo(1);

        // Once only: the request is consumed, not a mode.
        clock.advanceNanos(config.tickIntervalNanos());
        assertThat(countOf(session.tick(), FrameType.SNAPSHOT)).isZero();
    }

    @Test
    void reportsDroppedFramesToTheClient() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();
        session.recordDroppedFrames(7);
        session.recordDroppedFrames(3);

        assertThat(lastState(session.play()).droppedFrames()).isEqualTo(10L);
    }

    @Test
    void aTickThatHitsItsMessageBudgetSaysSoRatherThanPretendingItKeptUp() {
        // A budget of 100 against 5,000 messages in the window: the replay gets 100 of the way
        // and must not claim the position the speed implied.
        ReplayConfig config = new ReplayConfig(ReplayConfig.DEFAULT_TICK_INTERVAL_NANOS, 10, 100, 500, 20, 0.1, 1000.0);
        ReplaySession session = session(config, 1000.0);
        session.open();
        session.play();

        clock.advanceNanos(config.tickIntervalNanos());
        session.tick();
        List<Frame> frames = session.play();

        assertThat(lastState(frames).lagging()).isTrue();
        assertThat(lastState(frames).messagesReplayed()).isEqualTo(100L);
        assertThat(session.positionNanos())
                .as("the position is where the messages actually got to, not where the clock says")
                .isEqualTo(SyntheticSession.timestampOf(101));
    }

    // ---------------------------------------------------------------- lifecycle

    @Test
    void refusesToBeOpenedTwice() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        session.open();
        assertThatThrownBy(session::open).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void refusesCommandsBeforeItIsOpened() {
        ReplaySession session = session(ReplayConfig.defaults(), 1.0);
        assertThatThrownBy(session::play)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not been opened");
    }

    // ---------------------------------------------------------------- helpers

    private ReplaySession session(ReplayConfig config, double speed) {
        return openSession(SyntheticSession.messages(SESSION_MESSAGES), SyntheticSession.openingBook(), config, speed);
    }

    private ReplaySession openSession(
            List<SessionMessage> messages, BookImage opening, ReplayConfig config, double speed) {
        return new ReplaySession(
                "test-session",
                REF,
                new InMemoryReplaySource(messages, opening),
                clock,
                config,
                SurveillanceConfig.defaults(),
                speed);
    }

    private static SessionMessage message(
            int seq, EventType type, long orderId, int shares, long priceTicks, Side side) {
        return new SessionMessage(
                new MarketMessage(seq, SyntheticSession.timestampOf(seq), type, orderId, shares, priceTicks, side),
                null);
    }

    private static BookImage emptyOpeningBook() {
        return new OrderBook().image();
    }

    private static long countOf(List<Frame> frames, FrameType type) {
        return frames.stream().filter(frame -> frame.type() == type).count();
    }

    private static <T extends Frame> T only(List<Frame> frames, Class<T> type) {
        List<T> matching =
                frames.stream().filter(type::isInstance).map(type::cast).toList();
        assertThat(matching).as("expected exactly one %s", type.getSimpleName()).hasSize(1);
        return matching.get(0);
    }

    private static StateFrame lastState(List<Frame> frames) {
        List<StateFrame> states = frames.stream()
                .filter(StateFrame.class::isInstance)
                .map(StateFrame.class::cast)
                .toList();
        assertThat(states).isNotEmpty();
        return states.get(states.size() - 1);
    }

    private static int totalPrints(List<Frame> frames) {
        return frames.stream()
                .filter(TradesFrame.class::isInstance)
                .map(TradesFrame.class::cast)
                .mapToInt(frame -> frame.trades().size() + frame.omitted())
                .sum();
    }

    /**
     * What a client holding only the top N would have, given the frames it received.
     *
     * <p>Exists so a test can assert that the frame stream is <em>sufficient</em>: not that the
     * engine's own book is right -- the golden tests own that -- but that a receiver applying
     * nothing but snapshots and deltas ends up with the same view.
     */
    private static final class ClientBook {

        private final NavigableMap<Long, Long> bids = new TreeMap<>(Comparator.reverseOrder());
        private final NavigableMap<Long, Long> asks = new TreeMap<>();

        void apply(Frame frame) {
            switch (frame) {
                case SnapshotFrame snapshot -> {
                    bids.clear();
                    asks.clear();
                    snapshot.bids().forEach(level -> bids.put(level.priceTicks(), level.shares()));
                    snapshot.asks().forEach(level -> asks.put(level.priceTicks(), level.shares()));
                }
                case DeltaFrame delta -> delta.changes().forEach(this::applyChange);
                case TradesFrame ignored -> {
                    // Prints do not move the book; that is the whole reason they are a separate frame.
                }
                case AlertFrame ignored -> {
                    // Surveillance, phase 7. Never affects the book.
                }
                case StateFrame ignored -> {
                    // Position and throughput only.
                }
            }
        }

        private void applyChange(LevelUpdate change) {
            NavigableMap<Long, Long> side = change.side() == Side.BUY ? bids : asks;
            if (change.shares() == 0) {
                side.remove(change.priceTicks());
            } else {
                side.put(change.priceTicks(), change.shares());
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
