package dev.tape.engine.transport;

import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.ReplayCommand;
import dev.tape.engine.replay.ReplaySession;
import dev.tape.engine.replay.StateFrame;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drives one {@link ReplaySession}: ticks it, feeds it queued commands, delivers what it produces.
 *
 * <p>Everything impure about a replay lives here. The session is a state machine that turns time
 * into frames; this is the thing with a scheduler, a log, a socket behind it, and opinions about
 * what to do when a client stops reading.
 *
 * <h2>Concurrency</h2>
 *
 * <p>Three kinds of thread touch a runner:
 *
 * <ul>
 *   <li>a <b>tick thread</b> from the shared scheduler, which is the only thread that advances the
 *       session;
 *   <li><b>HTTP threads</b> calling {@link #submit}, which only enqueue -- a bounded queue, so a
 *       client hammering the control endpoint cannot grow memory. Full means rejected, and the
 *       caller is told;
 *   <li>the <b>connection thread</b> calling {@link #terminate} when the socket closes.
 * </ul>
 *
 * <p>{@link ReplaySession} is not thread-safe and never made so. Instead every entry into it is
 * held under {@code engineLock}: the whole of a tick, and the {@code close} inside
 * {@link #terminate}. Without that, a socket closing mid-tick would release the replay source under
 * a read in progress. The lock is uncontended in the normal case -- ticks do not overlap, because a
 * fixed-<em>delay</em> schedule never re-enters a task that has not returned -- and is held for at
 * most one tick's work, which the engine bounds.
 *
 * <p>{@code lastState} is a volatile reference to an immutable record, published by the tick thread
 * and read by HTTP threads. That is the whole of the shared mutable state.
 */
public final class ReplayRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ReplayRunner.class);

    /**
     * Commands queued between ticks. Deep enough that a user dragging a scrubber never has a
     * command refused, shallow enough that a script cannot fill a heap with them.
     */
    private static final int COMMAND_QUEUE_CAPACITY = 64;

    private final ReplaySession engine;
    private final FrameSink sink;
    private final long tickIntervalNanos;
    private final Consumer<String> onTerminated;
    private final ReplayMeters meters;

    private final BlockingQueue<ReplayCommand> commands = new ArrayBlockingQueue<>(COMMAND_QUEUE_CAPACITY);
    private final ReentrantLock engineLock = new ReentrantLock();
    private final AtomicBoolean terminated = new AtomicBoolean();

    private volatile StateFrame lastState;
    private volatile ScheduledFuture<?> ticks;

    public ReplayRunner(ReplaySession engine, FrameSink sink, long tickIntervalNanos, Consumer<String> onTerminated) {
        this(engine, sink, tickIntervalNanos, onTerminated, ReplayMeters.NONE);
    }

    public ReplayRunner(
            ReplaySession engine,
            FrameSink sink,
            long tickIntervalNanos,
            Consumer<String> onTerminated,
            ReplayMeters meters) {
        this.engine = engine;
        this.sink = sink;
        this.tickIntervalNanos = tickIntervalNanos;
        this.onTerminated = onTerminated;
        this.meters = meters;
    }

    public String sessionId() {
        return engine.sessionId();
    }

    /**
     * The most recent {@link StateFrame} produced, whether or not the client received it.
     *
     * <p>What the REST control endpoint answers with. Deliberately the server's view rather than
     * the client's: a caller asking "what is the replay doing" wants the truth, not a replay of
     * whatever survived a slow socket.
     */
    public StateFrame lastState() {
        return lastState;
    }

    /**
     * Opens the session, sends its first frames, and starts ticking.
     *
     * @throws RuntimeException if the session cannot be opened -- an unreadable book, a session
     *     that is not intact. Nothing has been scheduled at that point.
     */
    public void start(ScheduledExecutorService scheduler) {
        open();
        // Fixed delay, not fixed rate: a tick that ran long must not have its missed executions
        // queued up behind it. The session's position comes from elapsed wall time, so a late tick
        // simply covers more session time -- catching up is automatic and needs no burst.
        ticks = scheduler.scheduleWithFixedDelay(
                this::tick, tickIntervalNanos, tickIntervalNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * Opens the session and sends its first frames, scheduling nothing.
     *
     * <p>Package-private, and the only reason it is separate from {@link #start}: a test that
     * drives ticks by hand -- against a clock it controls -- must not also have a timer firing
     * them, or nothing it asserts would be exact.
     */
    void open() {
        engineLock.lock();
        try {
            deliver(engine.open());
        } finally {
            engineLock.unlock();
        }
    }

    /**
     * Queues a command for the next tick.
     *
     * @return false when the queue is full, which is a client sending faster than the replay ticks.
     *     Refusing is the point: the alternative is an unbounded queue of stale scrubber positions.
     */
    public boolean submit(ReplayCommand command) {
        if (terminated.get()) {
            return false;
        }
        return commands.offer(command);
    }

    /** One scheduled tick. Package-private for the same reason as {@link #open()}. */
    void tick() {
        if (terminated.get()) {
            return;
        }
        engineLock.lock();
        try {
            if (terminated.get()) {
                return;
            }
            drainCommands();
            deliver(engine.tick());
            Throwable writeFailure = sink.failure();
            if (writeFailure != null) {
                terminate("frame delivery failed: " + writeFailure);
            }
        } catch (RuntimeException e) {
            // A book that will not reconcile, a session that is not intact. Not something to log
            // and tick past: the client would keep receiving frames from a book known to be wrong.
            log.error("replay {} failed; closing the connection", engine.sessionId(), e);
            terminate(describe(e));
        } catch (Error e) {
            // A scheduled task that throws is cancelled without a word, which would leave the
            // replay frozen and the client waiting forever. Tear it down first, then let it out.
            terminate(describe(e));
            throw e;
        } finally {
            engineLock.unlock();
        }
    }

    private void drainCommands() {
        ReplayCommand command;
        while ((command = commands.poll()) != null) {
            try {
                deliver(engine.execute(command));
            } catch (IllegalArgumentException | IllegalStateException e) {
                // A command the session refuses is the caller's mistake, not a broken replay.
                // Logged and skipped; the session keeps its state and the next STATE frame shows it.
                log.warn("replay {}: refused {} -- {}", engine.sessionId(), command, e.getMessage());
            }
        }
    }

    /**
     * Hands frames to the sink, stopping at the first sign the client is behind.
     *
     * <p>Everything after a discard in the same tick is discarded too, and the session is asked to
     * resynchronise: the snapshot it will send next supersedes all of it. Sending the remainder
     * would mean queueing frames that describe a book the client no longer has.
     */
    private void deliver(List<Frame> frames) {
        for (Frame frame : frames) {
            if (frame instanceof StateFrame state) {
                lastState = state;
            }
            int discarded = sink.offer(frame);
            if (discarded == 0) {
                meters.frameSent();
                continue;
            }
            meters.framesDropped(discarded);
            engine.recordDroppedFrames(discarded);
            engine.requestResync();
            log.warn(
                    "replay {}: client is behind; discarded {} frames ({} total on this connection)."
                            + " Next frame will be a resynchronising snapshot",
                    engine.sessionId(),
                    discarded,
                    sink.droppedFrames());
            return;
        }
    }

    /**
     * Stops the replay and releases everything behind it. Idempotent, and safe to call from any
     * thread.
     *
     * @param reason reported to the connection, which passes it to the client as a close reason.
     */
    public void terminate(String reason) {
        if (!terminated.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> scheduled = ticks;
        if (scheduled != null) {
            // false: never interrupt a tick in flight. It will see `terminated` and return, and
            // the lock below waits for it rather than tearing the source out from under it.
            scheduled.cancel(false);
        }
        engineLock.lock();
        try {
            engine.close();
        } finally {
            engineLock.unlock();
            sink.close();
            onTerminated.accept(reason);
        }
    }

    @Override
    public void close() {
        terminate("replay closed");
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
