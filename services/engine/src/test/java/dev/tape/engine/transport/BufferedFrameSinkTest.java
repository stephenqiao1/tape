package dev.tape.engine.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.PlaybackState;
import dev.tape.engine.replay.StateFrame;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * The bound, and what happens at it.
 *
 * <p>No threads: the sink is never started, so nothing drains it and the queue is exactly as full
 * as {@link BufferedFrameSink#offer} left it. That is the point -- "never queue unboundedly" is a
 * property of the offer path alone, and asserting it against a racing consumer would test the race
 * instead.
 */
class BufferedFrameSinkTest {

    private static final int CAPACITY = 4;

    /**
     * Records what actually reached the transport.
     *
     * <p>Synchronised because the sender writes to it from its own thread while the test reads it
     * from this one -- the only place in these tests where two threads meet.
     */
    private final List<Frame> written = Collections.synchronizedList(new ArrayList<>());

    @Test
    void acceptsFramesUpToCapacity() {
        try (BufferedFrameSink sink = new BufferedFrameSink("test", written::add, CAPACITY)) {
            for (int i = 1; i <= CAPACITY; i++) {
                assertThat(sink.offer(frame(i)))
                        .as("frame %d is within capacity", i)
                        .isZero();
            }
            assertThat(sink.queuedFrames()).isEqualTo(CAPACITY);
            assertThat(sink.droppedFrames()).isZero();
        }
    }

    @Test
    void overflowingEmptiesTheQueueAndReportsEveryFrameItDiscarded() {
        try (BufferedFrameSink sink = new BufferedFrameSink("test", written::add, CAPACITY)) {
            for (int i = 1; i <= CAPACITY; i++) {
                sink.offer(frame(i));
            }

            // The queued frames all describe book states the resynchronising snapshot supersedes,
            // so they go together with the frame that would not fit.
            assertThat(sink.offer(frame(CAPACITY + 1))).isEqualTo(CAPACITY + 1);
            assertThat(sink.queuedFrames()).isZero();
            assertThat(sink.droppedFrames()).isEqualTo(CAPACITY + 1);
        }
    }

    @Test
    void aClientThatNeverReadsCannotGrowTheQueueByOneFrame() {
        int frames = 100_000;
        try (BufferedFrameSink sink = new BufferedFrameSink("test", written::add, CAPACITY)) {
            for (int i = 1; i <= frames; i++) {
                sink.offer(frame(i));
                assertThat(sink.queuedFrames())
                        .as("memory must not track how far behind a client is")
                        .isLessThanOrEqualTo(CAPACITY);
            }

            // Conservation: a frame is either still queued or was counted as dropped, and nothing
            // is in between. Note that being accepted is not being safe -- a frame sitting in the
            // queue is discarded along with the rest when the next overflow empties it, and it is
            // counted then. That is what makes the number in a STATE frame trustworthy.
            assertThat(sink.droppedFrames() + sink.queuedFrames()).isEqualTo((long) frames);
            assertThat(sink.droppedFrames()).isGreaterThan(0L);
        }
    }

    @Test
    void deliversQueuedFramesInOrderOnceStarted() {
        try (BufferedFrameSink sink = new BufferedFrameSink("test", written::add, CAPACITY)) {
            sink.offer(frame(1));
            sink.offer(frame(2));
            sink.offer(frame(3));

            sink.start();
            awaitWritten(3);
            assertThat(sink.failure()).isNull();
        }
        assertThat(written.stream().map(Frame::frameSeq).toList()).containsExactly(1L, 2L, 3L);
    }

    @Test
    void keepsAWriteFailureForItsOwnerToActOnInsteadOfSwallowingIt() {
        FrameWriter brokenPeer = frame -> {
            throw new IOException("peer is gone");
        };
        try (BufferedFrameSink sink = new BufferedFrameSink("test", brokenPeer, CAPACITY)) {
            sink.offer(frame(1));
            sink.start();

            await(() -> sink.failure() != null, "a write failure to be recorded");
            assertThat(sink.failure()).isInstanceOf(IOException.class).hasMessage("peer is gone");
        }
    }

    @Test
    void refusesACapacityThatIsNotACapacity() {
        assertThatThrownBy(() -> new BufferedFrameSink("test", written::add, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Waits for the sender to catch up.
     *
     * <p>A condition with a deadline, not a sleep: it returns the moment the frames arrive, and
     * fails loudly rather than passing slowly if they never do.
     */
    private void awaitWritten(int count) {
        await(() -> written.size() >= count, count + " frames to be delivered");
        assertThat(written).hasSize(count);
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(condition.getAsBoolean())
                .as("waited ten seconds for %s", what)
                .isTrue();
    }

    private static Frame frame(long frameSeq) {
        return new StateFrame(
                frameSeq,
                0L,
                "test",
                "TEST",
                LocalDate.of(2012, 6, 21),
                PlaybackState.PLAYING,
                1.0,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                false,
                50_000_000L,
                10);
    }
}
