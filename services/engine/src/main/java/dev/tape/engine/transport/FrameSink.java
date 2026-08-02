package dev.tape.engine.transport;

import dev.tape.engine.replay.Frame;

/**
 * Where a replay's frames go, and the place backpressure is decided.
 *
 * <p>{@link #offer} must never block. The thread calling it is the tick thread, shared by every
 * replay in the process; a blocking write to one slow client would stall the others. So a sink
 * queues, and when the queue is full it <em>discards</em> and says how much -- it never grows to
 * absorb the difference.
 */
public interface FrameSink extends AutoCloseable {

    /**
     * Hands over a frame without blocking.
     *
     * @return {@code 0} when the frame was accepted. Otherwise the number of frames discarded,
     *     including this one, because the client is not reading fast enough. A non-zero answer
     *     obliges the caller to request a resynchronising snapshot: the client's book is now stale
     *     and no incremental update can repair it.
     */
    int offer(Frame frame);

    /** Frames discarded on this sink since it opened. */
    long droppedFrames();

    /**
     * What went wrong while writing, or {@code null}.
     *
     * <p>Writes happen on the sink's own thread, so a failure cannot be thrown back at the caller.
     * It is kept here instead and polled, rather than logged and forgotten -- a connection whose
     * writes are failing is finished, and the replay behind it should be torn down rather than left
     * ticking into a socket nobody is reading.
     */
    Throwable failure();

    /** Stops the sink and releases the underlying transport. Idempotent. */
    @Override
    void close();
}
