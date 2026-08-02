package dev.tape.engine.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * What the management port is allowed to serve.
 *
 * <p>Asserted against {@code application.yml} rather than by starting a context and probing URLs.
 * The reason is what the failure would look like: a context test proves the endpoints this build
 * happens to have on its classpath are or are not reachable, and says nothing about the one added
 * next month by a starter somebody pulled in. The configuration is the control, so the
 * configuration is what is pinned -- an allow-list, and specifically not {@code *}.
 *
 * <p>Why it matters here specifically: this process resolves {@code ANTHROPIC_API_KEY} and
 * {@code OPENAI_API_KEY} from its environment, and the actuator's {@code env} and
 * {@code configprops} endpoints print resolved configuration. Exposing the default set would put a
 * credential one unauthenticated GET away. {@code docs/security.md} records the check.
 */
class ActuatorExposureTest {

    private final Properties config = load();

    private static Properties load() {
        try {
            ClassPathResource resource = new ClassPathResource("application.yml");
            List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("application", resource);
            Properties flattened = new Properties();
            for (PropertySource<?> source : sources) {
                if (source instanceof org.springframework.core.env.EnumerablePropertySource<?> enumerable) {
                    for (String name : enumerable.getPropertyNames()) {
                        Object value = enumerable.getProperty(name);
                        if (value != null) {
                            flattened.setProperty(name, value.toString());
                        }
                    }
                }
            }
            return flattened;
        } catch (IOException e) {
            throw new IllegalStateException("could not read application.yml", e);
        }
    }

    @Test
    void exposesOnlyHealthAndPrometheus() {
        String exposed = config.getProperty("management.endpoints.web.exposure.include");

        assertThat(exposed).isNotNull();
        assertThat(exposed.split(",")).containsExactlyInAnyOrder("health", "prometheus");
    }

    /**
     * The one value that must never appear here.
     *
     * <p>A wildcard is the difference between two endpoints and every endpoint the classpath
     * happens to provide, which is a set this repository does not control.
     */
    @Test
    void neverExposesTheWildcard() {
        assertThat(config.getProperty("management.endpoints.web.exposure.include"))
                .doesNotContain("*");
    }

    /** Component detail names every dependency and whether it is reachable. Not for an open port. */
    @Test
    void hidesHealthComponentDetail() {
        assertThat(config.getProperty("management.endpoint.health.show-details"))
                .isEqualTo("never");
    }

    /**
     * Traces do not leave the process unless an operator says so.
     *
     * <p>A default that exported would mean every developer's laptop posting to whatever host was
     * written down once, and spans carry symbols and session ids. Exporting is opt-in; producing
     * spans is not, so the timers work either way.
     */
    @Test
    void exportsTracesOffTheBoxOnlyWhenTurnedOn() {
        assertThat(config.getProperty("management.otlp.tracing.export.enabled"))
                .isEqualTo("${TAPE_OTLP_EXPORT_ENABLED:false}");
    }

    /** No credential is written down here; they are resolved from the environment at wiring time. */
    @Test
    void containsNoApiKey() {
        try (InputStream in = new ClassPathResource("application.yml").getInputStream()) {
            String yaml = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(yaml)
                    .doesNotContain("sk-ant-")
                    .doesNotContain("sk-proj-")
                    .doesNotContain("api-key:");
        } catch (IOException e) {
            throw new IllegalStateException("could not read application.yml", e);
        }
    }
}
