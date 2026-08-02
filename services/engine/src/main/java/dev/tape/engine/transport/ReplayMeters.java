package dev.tape.engine.transport;

/**
 * Counts of what the transport actually delivered.
 *
 * <p>Declared here rather than taking a Micrometer type, for the same reason {@link FrameSink} is
 * declared here: the transport should be describable without naming a monitoring vendor, and a
 * test that drives a runner should not have to construct a meter registry to do it.
 *
 * <p>Two counters, both of which answer a question the load test asks: how many frames left this
 * process, and how many were thrown away because a client could not keep up. The second is the one
 * that matters -- a drop is the visible symptom of backpressure, and a replay that silently drops
 * under load is indistinguishable from one that is keeping up unless somebody is counting.
 *
 * <p>Implementations must be safe to call from the tick threads of many replays at once.
 */
public interface ReplayMeters {

    /** One frame handed to a client's queue. */
    void frameSent();

    /**
     * Frames discarded because a client's queue overflowed.
     *
     * @param count how many went at once. Overflow empties the queue, so this is a batch rather
     *     than a single frame.
     */
    void framesDropped(int count);

    /**
     * Counts nothing.
     *
     * <p>What tests use, and what a runner constructed without metrics falls back to. Not a stub
     * with assertions on it -- there is nothing here worth asserting, and a test that checked a
     * counter was incremented would be testing Micrometer.
     */
    ReplayMeters NONE = new ReplayMeters() {

        @Override
        public void frameSent() {
            // Intentionally empty.
        }

        @Override
        public void framesDropped(int count) {
            // Intentionally empty.
        }
    };
}
