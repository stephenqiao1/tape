package dev.tape.engine.replay;

/**
 * The knobs a replay is built with. Immutable, validated once, never read from the environment.
 *
 * @param tickIntervalNanos how often the replay advances and emits. This is the coalescing window:
 *     one aggregated {@link DeltaFrame} per tick, not one per message. Shorter is smoother and
 *     costs more frames; longer coalesces harder. 50 ms -- 20 frames a second -- is below what a
 *     person perceives as lag and above what a browser can usefully redraw.
 * @param depth levels per side in a {@link SnapshotFrame}. Also the width of the window a {@link
 *     DeltaFrame} diffs, so it bounds a delta at {@code 4 * depth} entries -- per side, up to
 *     {@code depth} levels that changed and up to {@code depth} that left the view.
 * @param maxMessagesPerTick the per-tick work budget. Without it, one tick at 1000x spanning a
 *     busy fifty seconds would read an unbounded result set and block the tick thread for as long
 *     as it took. When the budget binds, the replay advances as far as it got, says so via {@link
 *     StateFrame#lagging()}, and re-anchors rather than trying to catch up forever.
 * @param maxTradesPerFrame the per-frame print cap. Bounds the memory a queued frame can hold,
 *     which matters because frames sit in a bounded queue and "bounded in count" is not bounded in
 *     bytes unless each one is too.
 * @param stateIntervalTicks ticks between unsolicited {@link StateFrame}s. Commands emit one
 *     immediately regardless. At the default tick interval, 20 is once a second.
 * @param minSpeed slowest playback, session seconds per wall-clock second.
 * @param maxSpeed fastest playback.
 */
public record ReplayConfig(
        long tickIntervalNanos,
        int depth,
        int maxMessagesPerTick,
        int maxTradesPerFrame,
        int stateIntervalTicks,
        double minSpeed,
        double maxSpeed) {

    /** 50 ms: 20 frames a second. */
    public static final long DEFAULT_TICK_INTERVAL_NANOS = 50_000_000L;

    public static final int DEFAULT_DEPTH = 10;

    /**
     * 50,000 messages a tick, which the book core applies in roughly 12 ms at its measured
     * 4.2M messages/sec -- comfortably inside a 50 ms tick, with room for the read that fetched
     * them.
     */
    public static final int DEFAULT_MAX_MESSAGES_PER_TICK = 50_000;

    public static final int DEFAULT_MAX_TRADES_PER_FRAME = 500;

    /** 20 ticks: one STATE frame a second at the default cadence. */
    public static final int DEFAULT_STATE_INTERVAL_TICKS = 20;

    public static final double MIN_SPEED = 0.1;
    public static final double MAX_SPEED = 1000.0;

    public ReplayConfig {
        if (tickIntervalNanos <= 0) {
            throw new IllegalArgumentException("tickIntervalNanos must be positive, got: " + tickIntervalNanos);
        }
        if (depth <= 0) {
            throw new IllegalArgumentException("depth must be positive, got: " + depth);
        }
        if (maxMessagesPerTick <= 0) {
            throw new IllegalArgumentException("maxMessagesPerTick must be positive, got: " + maxMessagesPerTick);
        }
        if (maxTradesPerFrame <= 0) {
            throw new IllegalArgumentException("maxTradesPerFrame must be positive, got: " + maxTradesPerFrame);
        }
        if (stateIntervalTicks <= 0) {
            throw new IllegalArgumentException("stateIntervalTicks must be positive, got: " + stateIntervalTicks);
        }
        if (!(minSpeed > 0)) {
            throw new IllegalArgumentException("minSpeed must be positive, got: " + minSpeed);
        }
        if (!(maxSpeed >= minSpeed)) {
            throw new IllegalArgumentException("maxSpeed " + maxSpeed + " is below minSpeed " + minSpeed);
        }
    }

    /** The documented defaults. */
    public static ReplayConfig defaults() {
        return new ReplayConfig(
                DEFAULT_TICK_INTERVAL_NANOS,
                DEFAULT_DEPTH,
                DEFAULT_MAX_MESSAGES_PER_TICK,
                DEFAULT_MAX_TRADES_PER_FRAME,
                DEFAULT_STATE_INTERVAL_TICKS,
                MIN_SPEED,
                MAX_SPEED);
    }

    /** The same config at a different book depth, for a client that asked for one. */
    public ReplayConfig withDepth(int newDepth) {
        return new ReplayConfig(
                tickIntervalNanos,
                newDepth,
                maxMessagesPerTick,
                maxTradesPerFrame,
                stateIntervalTicks,
                minSpeed,
                maxSpeed);
    }

    /**
     * {@code speed} if it is within range.
     *
     * @throws IllegalArgumentException otherwise. Clamping silently would leave a client believing
     *     it was playing at a speed it was not, and a STATE frame contradicting the request it just
     *     made is a worse bug to find than a rejection.
     */
    public double requireSpeedInRange(double speed) {
        if (!(speed >= minSpeed) || !(speed <= maxSpeed)) {
            throw new IllegalArgumentException("speed must be between " + minSpeed + " and " + maxSpeed + ", got: "
                    + speed + " (NaN and infinity are also rejected here)");
        }
        return speed;
    }
}
