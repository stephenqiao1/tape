package dev.tape.engine.config;

import dev.tape.engine.observability.MicrometerReplayMeters;
import dev.tape.engine.transport.ReplayMeters;
import dev.tape.engine.transport.ReplayRegistry;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * What this process publishes about itself.
 *
 * <p>Two kinds of thing. <b>Counters</b> are pushed from the code that does the work
 * ({@link MicrometerReplayMeters}); <b>gauges</b> are pulled from state that already exists, which
 * is why {@code sessions.active} needs no instrumentation in the registry it reads -- a gauge over
 * an accessor cannot drift from the thing it measures.
 *
 * <p>Timers are not here at all. Every one of them comes free from the {@code Observation} calls in
 * {@code TapeObservation} -- one instrumentation point per operation, emitting a span and a timer
 * together, rather than two that can disagree.
 */
@Configuration
public class ObservabilityConfig {

    /**
     * The counters the transport increments.
     *
     * <p>Constructed here rather than inside {@code transport} so that package keeps naming
     * {@link ReplayMeters} and not Micrometer. The load test reads exactly these two.
     */
    @Bean
    ReplayMeters replayMeters(MeterRegistry registry) {
        return new MicrometerReplayMeters(registry);
    }

    /**
     * How many replays are running.
     *
     * <p>There is a real cycle here: {@link ReplayRegistry} needs {@link ReplayMeters}, and this
     * gauge needs the registry. {@link ObjectProvider} breaks it by deferring the lookup to the
     * moment the gauge is read.
     *
     * <p>Not {@code @Lazy}, which was the first thing tried and is wrong: {@code @Lazy} injects a
     * CGLIB proxy, {@code ReplayRegistry} is {@code final}, and the context fails to start. The
     * provider needs no proxy, so the registry stays final.
     *
     * <p>Zero until the registry exists. A metrics endpoint scraped during startup should report
     * "no replays" rather than fail the scrape.
     */
    @Bean
    MeterBinder replaySessionsGauge(ObjectProvider<ReplayRegistry> replays) {
        return registry -> Gauge.builder("tape.replay.sessions.active", replays, ObservabilityConfig::activeOrZero)
                .description("Replays currently connected and ticking.")
                .baseUnit("sessions")
                // Strong: a gauge holds its source weakly by default, and an ObjectProvider held
                // only by the meter would be collectible while the meter is still registered --
                // which reports NaN rather than a count.
                .strongReference(true)
                .register(registry);
    }

    private static double activeOrZero(ObjectProvider<ReplayRegistry> replays) {
        ReplayRegistry registry = replays.getIfAvailable();
        return registry == null ? 0 : registry.activeReplays();
    }
}
