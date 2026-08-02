package dev.tape.engine.replay;

import dev.tape.engine.port.Clock;

/**
 * A clock that only moves when a test moves it.
 *
 * <p>The reason {@link dev.tape.engine.port.Clock} is an interface at all. Sixty seconds of session
 * time at 10x is six seconds of wall time; with this, it is 120 method calls and the assertion is
 * an exact frame count rather than "roughly the right number, most of the time". A test that waited
 * would be slow, flaky, and unable to say anything precise -- which is three ways of saying it
 * would not be a test.
 */
public final class FakeClock implements Clock {

    /** An arbitrary non-zero start, so a test cannot accidentally pass by assuming time begins at 0. */
    private static final long START_NANOS = 1_234_567_890_000L;

    private long nanos = START_NANOS;

    @Override
    public long nanoTime() {
        return nanos;
    }

    /** Moves time forward. Never backwards -- a monotonic clock does not, and neither does this. */
    public void advanceNanos(long amount) {
        if (amount < 0) {
            throw new IllegalArgumentException("a monotonic clock does not go backwards, got: " + amount);
        }
        nanos += amount;
    }
}
