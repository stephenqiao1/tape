package dev.tape.engine.config;

import dev.tape.engine.adapter.AnthropicLanguageModel;
import dev.tape.engine.adapter.OpenAiLanguageModel;
import dev.tape.engine.adapter.PostgresNarrativeStore;
import dev.tape.engine.narrative.LanguageModel;
import dev.tape.engine.narrative.NarrativeConfig;
import dev.tape.engine.narrative.NarrativeService;
import dev.tape.engine.port.AlertStore;
import dev.tape.engine.port.Clock;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.NarrativeStore;
import dev.tape.engine.port.SnapshotStore;
import dev.tape.engine.service.SessionNarrator;
import io.micrometer.observation.ObservationRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Wires the narrative layer to its models, its credentials and its store.
 *
 * <p>Credentials are read here and nowhere else. {@link NarrativeConfig} is a pure record bound
 * from {@code application.yml}, and it deliberately holds no API key and no endpoint: a value type
 * that carries a secret is a value type that ends up in a log line, a test fixture, or a
 * {@code toString()} on an error page.
 *
 * <p><b>A provider with no key is simply not created.</b> That is the normal way to run this
 * repository -- there are no credentials in the default configuration, so every narrative comes
 * back "unavailable" with a reason, every alert still renders with its full structured evidence,
 * and the viewer still works. Nothing here fails at startup for want of a key, because failing to
 * start is a worse answer than working without the optional part.
 */
@Configuration
public class NarrativeConfiguration {

    private static final Logger log = LoggerFactory.getLogger(NarrativeConfiguration.class);

    /**
     * Per-call ceiling. A frontier model reasoning before it answers can take tens of seconds, and
     * a batch of hundreds of alerts is a long enough job that a hung socket must not own it
     * forever.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    @Bean
    NarrativeConfig narrativeConfig(Environment environment) {
        // Same programmatic Binder as SurveillanceConfig, for the same reason: constructor binding
        // onto a pure record, with no Spring annotation inside the pure package and no second set
        // of mirror records free to drift from the first.
        return Binder.get(environment)
                .bind("tape.narrative", NarrativeConfig.class)
                .orElseGet(NarrativeConfig::defaults);
    }

    /**
     * The HTTP client both providers share.
     *
     * <p>One client, one connection pool. HTTP/2 by default, which multiplexes -- so a narration
     * run that eventually goes concurrent does not open a socket per alert.
     */
    @Bean
    HttpClient languageModelHttpClient() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * The service, and the providers it can reach.
     *
     * <p>The providers are built here rather than exposed as beans of their own. A
     * {@code List<LanguageModel>} parameter would be satisfied by Spring collecting every
     * {@code LanguageModel} bean, so publishing both the individual clients and a list of them
     * makes which one wins depend on bean-definition order -- and the failure mode of getting that
     * wrong is a provider that silently never runs.
     *
     * <p>Keys come from {@code ANTHROPIC_API_KEY} and {@code OPENAI_API_KEY}, or from the
     * corresponding {@code tape.narrative.*} properties. Base URLs are overridable so a test, a
     * proxy or a compatible endpoint can be pointed at without a code change.
     */
    @Bean
    NarrativeService narrativeService(
            NarrativeConfig config,
            HttpClient http,
            Clock clock,
            @Value("${tape.narrative.anthropic.api-key:${ANTHROPIC_API_KEY:}}") String anthropicKey,
            @Value("${tape.narrative.anthropic.base-url:}") String anthropicBaseUrl,
            @Value("${tape.narrative.openai.api-key:${OPENAI_API_KEY:}}") String openAiKey,
            @Value("${tape.narrative.openai.base-url:}") String openAiBaseUrl,
            ObservationRegistry observations) {

        List<LanguageModel> models = new ArrayList<>(2);
        if (!anthropicKey.isBlank()) {
            models.add(new AnthropicLanguageModel(
                    http, clock, anthropicKey, anthropicBaseUrl, REQUEST_TIMEOUT, observations));
        }
        if (!openAiKey.isBlank()) {
            models.add(new OpenAiLanguageModel(http, clock, openAiKey, openAiBaseUrl, REQUEST_TIMEOUT, observations));
        }
        if (models.isEmpty()) {
            log.info("no language model credentials configured; alerts will surface without narratives");
        }
        return new NarrativeService(config, models);
    }

    @Bean
    NarrativeStore narrativeStore(DataSource dataSource) {
        return new PostgresNarrativeStore(dataSource);
    }

    @Bean
    SessionNarrator sessionNarrator(
            AlertStore alerts,
            NarrativeStore narratives,
            MessageStore messages,
            SnapshotStore snapshots,
            NarrativeService narrativeService,
            NarrativeConfig config,
            ObservationRegistry observations) {
        return new SessionNarrator(alerts, narratives, messages, snapshots, narrativeService, config, observations);
    }
}
