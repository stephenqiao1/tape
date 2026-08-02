package dev.tape.engine.transport;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.replay.FakeClock;
import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.FrameType;
import dev.tape.engine.replay.InMemoryReplaySource;
import dev.tape.engine.replay.ReplayCommand;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.replay.ReplaySession;
import dev.tape.engine.replay.SyntheticSession;
import dev.tape.engine.surveillance.SurveillanceConfig;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What a slow client actually experiences, end to end and without a scheduler.
 *
 * <p>{@link BufferedFrameSinkTest} proves the queue cannot grow. This proves the other half: that
 * the runner <em>reacts</em> to a discard by asking the session to resynchronise, and that the very
 * next frame the client is offered is a full book rather than a delta onto a stale one. Neither
 * half is worth much alone.
 *
 * <p>The clock and the ticks are both driven by the test, so every assertion is exact.
 */
class ReplayRunnerTest {

    private static final SessionRef REF = new SessionRef("TEST", LocalDate.of(2012, 6, 21));

    /** Small enough that a handful of ticks overflows it, so the drop path is the normal path. */
    private static final int CAPACITY = 4;

    private final FakeClock clock = new FakeClock();
    private final ReplayConfig config = ReplayConfig.defaults();

    @Test
    void aClientThatStopsReadingIsResynchronisedInsteadOfBufferedIndefinitely() {
        RecordingSink sink = new RecordingSink(CAPACITY);
        ReplayRunner runner = runner(sink);
        runner.open();
        runner.submit(new ReplayCommand.Play());

        for (int tick = 0; tick < 60; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            runner.tick();
        }

        assertThat(sink.queued)
                .as("nothing may accumulate for a client that never reads")
                .hasSizeLessThanOrEqualTo(CAPACITY);
        assertThat(sink.dropped)
                .as("a client this far behind must have lost frames")
                .isGreaterThan(0L);

        // The contract: after every discard, the next thing offered is a SNAPSHOT. A DELTA there
        // would be applied to a book the client no longer has.
        assertThat(sink.dropIndexes).isNotEmpty();
        for (int dropIndex : sink.dropIndexes) {
            List<Frame> after = sink.offered.subList(dropIndex + 1, sink.offered.size());
            assertThat(after).as("a discard must be followed by more frames").isNotEmpty();
            assertThat(after.get(0).type())
                    .as("the frame after a discard resynchronises the client")
                    .isEqualTo(FrameType.SNAPSHOT);
        }
    }

    @Test
    void tellsTheClientHowManyFramesItLost() {
        RecordingSink sink = new RecordingSink(CAPACITY);
        ReplayRunner runner = runner(sink);
        runner.open();
        runner.submit(new ReplayCommand.Play());

        for (int tick = 0; tick < 60; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            runner.tick();
        }

        assertThat(runner.lastState().droppedFrames())
                .as("the count in a STATE frame is what a client uses to know its gaps are real")
                .isEqualTo(sink.dropped);
    }

    @Test
    void aClientThatKeepsUpLosesNothingAndSeesNoGaps() {
        // The same run against a sink that always accepts: no drops, no resync snapshots beyond
        // the one on connect, and an unbroken frame sequence.
        RecordingSink sink = new RecordingSink(Integer.MAX_VALUE);
        ReplayRunner runner = runner(sink);
        runner.open();
        runner.submit(new ReplayCommand.Play());

        for (int tick = 0; tick < 60; tick++) {
            clock.advanceNanos(config.tickIntervalNanos());
            runner.tick();
        }

        assertThat(sink.dropped).isZero();
        assertThat(sink.offered.stream()
                        .filter(f -> f.type() == FrameType.SNAPSHOT)
                        .count())
                .isEqualTo(1);
        long expected = 1;
        for (Frame frame : sink.offered) {
            assertThat(frame.frameSeq()).isEqualTo(expected++);
        }
    }

    @Test
    void refusesCommandsOnceItsQueueIsFullRatherThanQueueingThemAll() {
        RecordingSink sink = new RecordingSink(Integer.MAX_VALUE);
        ReplayRunner runner = runner(sink);
        runner.open();

        int accepted = 0;
        for (int i = 0; i < 10_000; i++) {
            if (runner.submit(new ReplayCommand.Pause())) {
                accepted++;
            }
        }
        assertThat(accepted)
                .as("a caller commanding faster than the replay ticks is refused, not buffered")
                .isLessThan(10_000);
    }

    @Test
    void aTerminatedRunnerStopsTickingAndReportsWhy() {
        RecordingSink sink = new RecordingSink(Integer.MAX_VALUE);
        List<String> reasons = new ArrayList<>();
        ReplayRunner runner = new ReplayRunner(session(), sink, config.tickIntervalNanos(), reasons::add);
        runner.open();
        runner.submit(new ReplayCommand.Play());
        clock.advanceNanos(config.tickIntervalNanos());
        runner.tick();
        int beforeClose = sink.offered.size();

        runner.terminate("client went away");

        clock.advanceNanos(config.tickIntervalNanos());
        runner.tick();
        assertThat(sink.offered).hasSize(beforeClose);
        assertThat(reasons).containsExactly("client went away");
        assertThat(runner.submit(new ReplayCommand.Play())).isFalse();

        // Idempotent: a socket closing after the engine already gave up must not report twice.
        runner.terminate("and again");
        assertThat(reasons).containsExactly("client went away");
    }

    private ReplayRunner runner(FrameSink sink) {
        return new ReplayRunner(session(), sink, config.tickIntervalNanos(), reason -> {});
    }

    private ReplaySession session() {
        return new ReplaySession(
                "test-session",
                REF,
                new InMemoryReplaySource(SyntheticSession.messages(12_000), SyntheticSession.openingBook()),
                clock,
                config,
                SurveillanceConfig.defaults(),
                50.0);
    }

    /**
     * A sink with the same contract as {@link BufferedFrameSink} and none of its threads.
     *
     * <p>It records every frame it was <em>offered</em>, which a real sink has no reason to do and
     * which is the whole point here: the assertion is about what the runner hands over and in what
     * order, not about how a queue is drained.
     */
    private static final class RecordingSink implements FrameSink {

        private final int capacity;
        private final List<Frame> offered = new ArrayList<>();
        private final List<Frame> queued = new ArrayList<>();
        /** Positions in {@link #offered} where a discard happened. */
        private final List<Integer> dropIndexes = new ArrayList<>();

        private long dropped;

        RecordingSink(int capacity) {
            this.capacity = capacity;
        }

        @Override
        public int offer(Frame frame) {
            offered.add(frame);
            if (queued.size() < capacity) {
                queued.add(frame);
                return 0;
            }
            int discarded = queued.size() + 1;
            queued.clear();
            dropped += discarded;
            dropIndexes.add(offered.size() - 1);
            return discarded;
        }

        @Override
        public long droppedFrames() {
            return dropped;
        }

        @Override
        public Throwable failure() {
            return null;
        }

        @Override
        public void close() {
            queued.clear();
        }
    }
}
