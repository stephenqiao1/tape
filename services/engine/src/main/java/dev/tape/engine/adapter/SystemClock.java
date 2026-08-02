package dev.tape.engine.adapter;

import dev.tape.engine.port.Clock;

/**
 * The one place in production code that reads a clock.
 *
 * <p>{@code System.nanoTime()} appears here and nowhere else. Everything that needs to know how
 * much time has passed takes a {@link Clock}, which is why the replay engine can be tested by
 * handing it a counter instead of by waiting.
 *
 * <p>{@code nanoTime} rather than {@code currentTimeMillis} on purpose: it is monotonic and immune
 * to an NTP step, which a wall clock is not. A backwards step would make the replay compute a
 * negative elapsed time and jump its position.
 */
public final class SystemClock implements Clock {

    @Override
    public long nanoTime() {
        return System.nanoTime();
    }
}
