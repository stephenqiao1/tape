package dev.tape.engine.transport;

import dev.tape.engine.replay.Frame;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A bounded queue between the tick thread and a client, with a drop policy instead of growth.
 *
 * <h2>Why a queue at all</h2>
 *
 * <p>Writing to a socket blocks when the peer's receive window is full. One tick thread serves
 * every replay in the process, so a write from it would let one stalled browser stop every other
 * replay. The write therefore happens on this sink's own thread and the tick thread only enqueues.
 *
 * <h2>Why the queue is bounded, and what happens when it fills</h2>
 *
 * <p>An unbounded queue turns a slow client into an out-of-memory error: at 20 frames a second the
 * producer never blocks and never slows down, so the queue grows for as long as the client is
 * behind. A trading session is six and a half hours. So the queue has a hard capacity, and on
 * overflow it is <b>emptied</b> -- every queued frame plus the incoming one is discarded and
 * counted.
 *
 * <p>Discarding rather than blocking is safe only because of what follows: the caller is told how
 * many frames went, asks the replay for a resynchronising {@link
 * dev.tape.engine.replay.SnapshotFrame}, and the client's next frame is a complete book. Everything
 * discarded described a book state that the snapshot supersedes, which is exactly why dropping the
 * <em>oldest</em> would be pointless -- there is no partial repair here, only a fresh start.
 *
 * <p>Trades are discarded along with deltas. Coalescing cannot save them and a viewer's tape is a
 * rolling window, not a ledger; a client that needs every print reads the database.
 *
 * <h2>Threading</h2>
 *
 * <p>{@link #offer} is called only from the tick thread; {@code dropped} is therefore plain, not
 * atomic. {@link #drain} runs on the sink's own virtual thread and touches only the queue,
 * {@code running} and {@code failure}, both of which are volatile. The queue is the only shared
 * mutable structure and it is a concurrent one by design.
 */
public final class BufferedFrameSink implements FrameSink {

    /**
     * How long the sender waits for a frame before re-checking {@code running}. Bounds how long a
     * closed sink's thread lingers if the interrupt is missed; it is not a delivery latency, since
     * {@code take} wakes on the first frame.
     */
    private static final long POLL_TIMEOUT_MILLIS = 250L;

    private final BlockingQueue<Frame> queue;
    private final FrameWriter writer;
    private final String name;

    /** Reused by {@link #offer} on overflow so discarding does not allocate. Tick thread only. */
    private final List<Frame> discardBuffer;

    /** Tick thread only. */
    private long dropped;

    private volatile boolean running = true;
    private volatile Throwable failure;
    private volatile Thread sender;

    public BufferedFrameSink(String name, FrameWriter writer, int capacityFrames) {
        if (capacityFrames < 1) {
            throw new IllegalArgumentException("capacityFrames must be positive, got: " + capacityFrames);
        }
        this.name = name;
        this.writer = writer;
        this.queue = new ArrayBlockingQueue<>(capacityFrames);
        this.discardBuffer = new ArrayList<>(capacityFrames);
    }

    /**
     * Starts the sender.
     *
     * <p>Separate from the constructor so the thread cannot observe a half-built object, and so a
     * test can exercise {@link #offer}'s drop policy without ever draining anything.
     */
    public void start() {
        if (sender != null) {
            throw new IllegalStateException("sink " + name + " is already started");
        }
        sender = Thread.ofVirtual().name("replay-sink-" + name).start(this::drain);
    }

    @Override
    public int offer(Frame frame) {
        if (queue.offer(frame)) {
            return 0;
        }
        int discarded = queue.drainTo(discardBuffer) + 1;
        discardBuffer.clear();
        dropped += discarded;
        return discarded;
    }

    @Override
    public long droppedFrames() {
        return dropped;
    }

    @Override
    public Throwable failure() {
        return failure;
    }

    /** Frames waiting to be written. For tests asserting that the bound actually holds. */
    public int queuedFrames() {
        return queue.size();
    }

    private void drain() {
        try {
            while (running) {
                Frame frame = queue.poll(POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    writer.write(frame);
                }
            }
        } catch (InterruptedException e) {
            // Closing interrupts us. Restore the flag rather than swallow it: this thread is about
            // to end, but the next thing to read the status must not be lied to.
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // The client is gone or the encoding failed. Recorded, not logged and continued: the
            // owner polls this and tears the replay down.
            failure = e;
        } finally {
            running = false;
        }
    }

    @Override
    public void close() {
        running = false;
        Thread current = sender;
        if (current != null) {
            // Do not join: close() runs on the tick thread, and waiting here for a sender blocked
            // on a socket write is the stall the whole design exists to avoid.
            current.interrupt();
        }
        queue.clear();
    }
}
