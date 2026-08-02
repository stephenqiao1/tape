package dev.tape.engine.config;

import dev.tape.engine.adapter.JsonFrameCodec;
import dev.tape.engine.adapter.StoredReplaySourceFactory;
import dev.tape.engine.adapter.SystemClock;
import dev.tape.engine.port.Clock;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.ReplaySourceFactory;
import dev.tape.engine.replay.FrameCodec;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.service.SeekService;
import dev.tape.engine.surveillance.SurveillanceConfig;
import dev.tape.engine.transport.ReplayMeters;
import dev.tape.engine.transport.ReplayRegistry;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the replay engine to its ports.
 *
 * <p>Same pattern as {@link PersistenceConfig}: the classes stay plain objects a test can build
 * with constructor arguments, and Spring appears only here.
 *
 * <p>A test that wants an in-memory session rather than the database contributes its own
 * {@link ReplaySourceFactory} marked {@code @Primary}, which leaves the codec, the registry and the
 * rest of the real wiring exactly as production has it.
 */
@Configuration
public class ReplayConfiguration {

    @Bean
    Clock clock() {
        return new SystemClock();
    }

    @Bean
    FrameCodec frameCodec() {
        return new JsonFrameCodec();
    }

    @Bean
    ReplaySourceFactory replaySourceFactory(MessageStore messages, SeekService seekService) {
        return new StoredReplaySourceFactory(messages, seekService);
    }

    @Bean
    ReplayConfig replayConfig(
            @Value("${tape.replay.tick-interval:50ms}") Duration tickInterval,
            @Value("${tape.replay.depth:10}") int depth,
            @Value("${tape.replay.max-messages-per-tick:50000}") int maxMessagesPerTick,
            @Value("${tape.replay.max-trades-per-frame:500}") int maxTradesPerFrame,
            @Value("${tape.replay.state-interval-ticks:20}") int stateIntervalTicks) {
        return new ReplayConfig(
                tickInterval.toNanos(),
                depth,
                maxMessagesPerTick,
                maxTradesPerFrame,
                stateIntervalTicks,
                ReplayConfig.MIN_SPEED,
                ReplayConfig.MAX_SPEED);
    }

    /**
     * @param tickThreads size of the pool every replay's tick shares. Zero means "one per
     *     processor". Ticks are bounded work, so this is far smaller than the replay count.
     */
    @Bean(destroyMethod = "close")
    ReplayRegistry replayRegistry(
            ReplaySourceFactory sources,
            Clock clock,
            ReplayConfig config,
            SurveillanceConfig surveillance,
            ReplayMeters meters,
            @Value("${tape.replay.max-replays:64}") int maxReplays,
            @Value("${tape.replay.tick-threads:0}") int tickThreads) {
        return new ReplayRegistry(
                sources,
                clock,
                config,
                surveillance,
                () -> UUID.randomUUID().toString(),
                maxReplays,
                tickThreads > 0 ? tickThreads : Runtime.getRuntime().availableProcessors(),
                meters);
    }
}
