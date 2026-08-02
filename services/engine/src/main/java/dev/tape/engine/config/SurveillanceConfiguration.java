package dev.tape.engine.config;

import dev.tape.engine.adapter.PostgresAlertStore;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.service.SurveillanceScanner;
import dev.tape.engine.surveillance.SurveillanceConfig;
import io.micrometer.observation.ObservationRegistry;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Wires the detectors to their thresholds and their store.
 *
 * <p>{@link SurveillanceConfig} is bound with Boot's programmatic {@link Binder} rather than by
 * annotating it with {@code @ConfigurationProperties}. The alternative would be either a Spring
 * annotation inside the pure surveillance package, or a second set of records in this package that
 * mirror the first and are free to drift from them. The binder gives constructor binding on a plain
 * record with neither.
 *
 * <p>Falling back to {@link SurveillanceConfig#defaults()} when the whole prefix is absent keeps
 * tests and slices working without a yml. A <em>partially</em> specified prefix fails loudly, which
 * is right: half a threshold set is a mistake, and silently completing it from defaults would mean
 * a detector running on numbers nobody chose.
 */
@Configuration
public class SurveillanceConfiguration {

    @Bean
    SurveillanceConfig surveillanceConfig(Environment environment) {
        return Binder.get(environment)
                .bind("tape.surveillance", SurveillanceConfig.class)
                .orElseGet(SurveillanceConfig::defaults);
    }

    @Bean
    AlertStore alertStore(DataSource dataSource) {
        return new PostgresAlertStore(dataSource);
    }

    @Bean
    SurveillanceScanner surveillanceScanner(
            MessageStore messages,
            SnapshotStore snapshots,
            AlertStore alerts,
            SurveillanceConfig config,
            ObservationRegistry observations) {
        return new SurveillanceScanner(messages, snapshots, alerts, config, observations);
    }
}
