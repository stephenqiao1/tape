package dev.tape.engine.adapter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The one TimescaleDB container the persistence tests share.
 *
 * <p>Same image tag as {@code infra/docker-compose.yml}. Testing migrations that create
 * hypertables and compression policies against anything else -- H2 in particular -- would assert
 * that a fiction works, so {@code AGENTS.md} rules it out and this is what replaces it.
 *
 * <p>Started once for the JVM and reused, because starting this image costs seconds and every test
 * class that needs it wants the same thing. Each test is responsible for leaving the schema as it
 * found it, or for using {@link #freshDatabase()} when it cannot.
 */
final class TimescaleContainer {

    private static final DockerImageName IMAGE =
            DockerImageName.parse("timescale/timescaledb-ha:pg16").asCompatibleSubstituteFor("postgres");

    private static final PostgreSQLContainer<?> INSTANCE = start();

    /** Keeps pool names unique, so two pools onto one database are distinguishable in a dump. */
    private static final AtomicInteger POOL_SEQUENCE = new AtomicInteger();

    private TimescaleContainer() {}

    private static PostgreSQLContainer<?> start() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>(IMAGE)
                .withDatabaseName("tape")
                .withUsername("tape")
                .withPassword("tape");
        container.start();
        // No shutdown hook: Testcontainers' Ryuk sidecar reaps the container when the JVM exits.
        return container;
    }

    static String username() {
        return INSTANCE.getUsername();
    }

    static String password() {
        return INSTANCE.getPassword();
    }

    /**
     * Creates an empty database and returns a pooled {@link DataSource} for it.
     *
     * <p>Per test class, so one class's migrations cannot be another's starting state. Cheaper than
     * a container per class by two orders of magnitude, and just as isolated.
     */
    static DataSource freshDatabase(String name) {
        String database = sanitise(name);
        try (Connection admin = DriverManager.getConnection(INSTANCE.getJdbcUrl(), username(), password());
                Statement statement = admin.createStatement()) {
            // CREATE DATABASE cannot run inside a transaction, hence a bare statement.
            statement.execute("DROP DATABASE IF EXISTS " + database);
            statement.execute("CREATE DATABASE " + database);
        } catch (SQLException e) {
            throw new IllegalStateException("could not create test database " + database, e);
        }

        return connectTo(database);
    }

    /**
     * A brand-new pool onto an existing database.
     *
     * <p>Needed because TimescaleDB will not let a session that has dropped the extension create it
     * again -- the backend has to reconnect first. A pooled connection that has seen a
     * {@code DROP EXTENSION} is therefore poisoned for any later {@code CREATE EXTENSION}, and
     * which connection a caller gets is a coin toss. Reconnecting makes that deterministic instead
     * of leaving a test to fail one run in three.
     */
    static DataSource connectTo(String name) {
        String database = sanitise(name);
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(INSTANCE.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1"));
        config.setUsername(username());
        config.setPassword(password());
        config.setMaximumPoolSize(4);
        config.setPoolName(database + "-" + POOL_SEQUENCE.incrementAndGet());
        return new HikariDataSource(config);
    }

    /** Database names come from test class names, but reject anything else loudly. */
    private static String sanitise(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.matches("[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("unusable database name: " + name);
        }
        return lower;
    }
}
