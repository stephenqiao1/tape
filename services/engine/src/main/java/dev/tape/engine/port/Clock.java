package dev.tape.engine.port;

/**
 * A monotonic nanosecond time source.
 *
 * <p>The replay engine measures wall-clock elapsed time to decide how far to advance session time.
 * That is the one impure thing it needs, so it arrives through this interface rather than by
 * calling {@code System.nanoTime()} -- which appears in exactly one production class, {@code
 * dev.tape.engine.adapter.SystemClock}. Everything else, tests included, gets a clock it controls.
 *
 * <p>Only differences between two readings are meaningful. There is no epoch here and no relation
 * to session timestamps, which are nanoseconds after midnight and come from the data.
 */
public interface Clock {

    /**
     * A reading of a monotonic timer, in nanoseconds.
     *
     * <p>Must never go backwards between calls on the same clock. Implementations that wrap a
     * wall-clock source are wrong: an NTP step backwards would make the replay engine compute a
     * negative elapsed time and jump the position.
     */
    long nanoTime();
}
