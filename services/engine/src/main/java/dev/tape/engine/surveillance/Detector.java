package dev.tape.engine.surveillance;

/**
 * One rule.
 *
 * <p>Sees every message in order, along with the book on either side of it, and emits alerts into a
 * sink. A sink rather than a returned list because a detector says nothing on almost every message
 * -- a full session is 400,000 events across five detectors, and two million empty lists is two
 * million allocations bought for nothing.
 *
 * <h2>Determinism</h2>
 *
 * <p>Implementations must be a pure function of the message sequence they have been shown. No
 * clock, no randomness, no iteration over unordered collections, no dependence on how the caller
 * batched the stream. Feeding the same session twice, in a replay or in a batch scan, must produce
 * the same alerts in the same order -- that is what makes an alert a finding rather than an
 * observation about one particular run.
 *
 * <h2>Bounds</h2>
 *
 * <p>Every rule here needs history, and a trading day is long enough that "keep what might matter"
 * becomes a leak. Implementations state their bound and evict against it; the bounds are
 * configuration, documented in {@code docs/detectors/}.
 */
public interface Detector {

    DetectorType type();

    /**
     * Consumes one message.
     *
     * <p>Called for every message of the session in seq order, including those a rule has no
     * interest in -- a detector that only cares about executions still needs to see cancellations
     * to know that time has passed.
     */
    void observe(MarketEvent event, AlertSink sink);

    /**
     * Called once after the last message.
     *
     * <p>For rules that can only be decided at the end. Marking the close is the whole reason this
     * exists: "the final minutes" is not knowable until there are no more minutes.
     *
     * @param lastSeq seq of the final message of the session.
     * @param lastTimestampNanos its timestamp, which is what defines the close -- the data says
     *     when the session ended, not a wall clock and not a hardcoded 16:00.
     */
    default void sessionEnded(long lastSeq, long lastTimestampNanos, AlertSink sink) {
        // Most rules resolve as they go.
    }

    /** Discards all accumulated state. For reuse across sessions, or after a seek. */
    void reset();
}
