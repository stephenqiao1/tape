package dev.tape.engine.config;

import dev.tape.engine.adapter.PostgresMessageStore;
import dev.tape.engine.adapter.PostgresSnapshotStore;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.service.SeekService;
import io.micrometer.observation.ObservationRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the Postgres adapters to their ports.
 *
 * <p>Constructed here rather than annotated on the classes themselves, so the adapters stay plain
 * objects that a test can build with a {@link DataSource} and nothing else.
 */
@Configuration
public class PersistenceConfig {

    @Bean
    MessageStore messageStore(DataSource dataSource) {
        return new PostgresMessageStore(dataSource);
    }

    @Bean
    SnapshotStore snapshotStore(DataSource dataSource) {
        return new PostgresSnapshotStore(dataSource);
    }

    @Bean
    SeekService seekService(MessageStore messages, SnapshotStore snapshots, ObservationRegistry observations) {
        return new SeekService(messages, snapshots, observations);
    }

    @Bean
    dev.tape.engine.service.SnapshotBuilder snapshotBuilder(
            MessageStore messages, SnapshotStore snapshots, @Value("${tape.snapshot.interval:10000}") int interval) {
        return new dev.tape.engine.service.SnapshotBuilder(messages, snapshots, interval);
    }
}
