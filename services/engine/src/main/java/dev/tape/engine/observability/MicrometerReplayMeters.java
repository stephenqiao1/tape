package dev.tape.engine.observability;

import dev.tape.engine.transport.ReplayMeters;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Frame counters, in Prometheus.
 *
 * <p>Two monotonic counters rather than gauges. A gauge over "frames dropped by the replays running
 * right now" reads zero the moment a struggling client disconnects, which is exactly when somebody
 * is looking; a counter keeps the fact that it happened.
 *
 * <p>Untagged on purpose. Tagging by session id would mint a time series per WebSocket connection
 * -- unbounded, since ids are generated per connect -- and the question these answer is about the
 * process, not about one viewer. Which replay is struggling is a question for the trace and the log
 * line, both of which carry the id.
 *
 * <p>Micrometer counters are safe to increment from any thread, which is what the replay tick
 * threads do.
 */
public final class MicrometerReplayMeters implements ReplayMeters {

    private final Counter framesSent;
    private final Counter framesDropped;

    public MicrometerReplayMeters(MeterRegistry registry) {
        this.framesSent = Counter.builder("tape.replay.frames.sent")
                .description("Frames handed to a client connection's queue.")
                .baseUnit("frames")
                .register(registry);
        this.framesDropped = Counter.builder("tape.replay.frames.dropped")
                .description("Frames discarded because a client's queue overflowed, "
                        + "each followed by a resynchronising snapshot.")
                .baseUnit("frames")
                .register(registry);
    }

    @Override
    public void frameSent() {
        framesSent.increment();
    }

    @Override
    public void framesDropped(int count) {
        framesDropped.increment(count);
    }
}
