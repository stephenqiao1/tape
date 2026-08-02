package dev.tape.engine.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tape.engine.narrative.Completion;
import dev.tape.engine.narrative.CompletionRequest;
import dev.tape.engine.narrative.LanguageModel;
import dev.tape.engine.narrative.LanguageModelException;
import dev.tape.engine.observability.TapeObservation;
import dev.tape.engine.port.Clock;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

/**
 * The JSON-over-HTTP half that both vendors share.
 *
 * <p>One POST, one body, one timing measurement, one error policy. Subclasses supply the three
 * things that actually differ between providers: the auth headers, the request shape, and where
 * the reply and the token counts live in the response.
 *
 * <p>{@link java.net.http.HttpClient} rather than a vendor SDK. That is a deliberate call against
 * this repository's grain in one direction and with it in another, and the reasoning is in
 * {@code docs/ai-architecture.md} § "Why there is no vendor SDK here": the requirement is a single
 * interface that demonstrably spans two providers, and an interface with a first-class
 * implementation on one side and a hand-rolled one on the other is not that. Both sides are
 * hand-rolled, both are about a hundred lines, and neither adds a dependency. What it costs is
 * that the wire shapes are this repository's responsibility to keep current -- so each subclass
 * documents exactly which fields it reads.
 *
 * <h2>No retries</h2>
 *
 * <p>A failed call degrades to "narrative unavailable" with a reason and the batch continues. A
 * retry loop buried here would turn a rate-limited vendor into a run that takes an unpredictable
 * amount of time and spends an unpredictable amount of money, and re-running the narrate command
 * is a cheaper, more visible retry that a person chose.
 *
 * <h2>Prompt caching</h2>
 *
 * <p>Not used. The system prompt is a stable prefix and would be a candidate, but the cache-write
 * premium and the per-model minimum prefix length are two more numbers the cost dashboard would
 * have to price correctly to stay honest. Enabling it means teaching {@code ModelSpec} about
 * cache-read and cache-write rates, not just setting a flag.
 *
 * <p>Thread-safe: {@link HttpClient} and {@link ObjectMapper} both are, and nothing else is held.
 */
abstract class HttpLanguageModel implements LanguageModel {

    /** Characters of an error body quoted back. Enough to identify the failure, not a log dump. */
    private static final int ERROR_BODY_LIMIT = 400;

    private static final long NANOS_PER_MILLI = 1_000_000L;

    protected final ObjectMapper mapper = new ObjectMapper();

    private final HttpClient http;
    private final Clock clock;
    private final URI endpoint;
    private final Duration timeout;
    private final ObservationRegistry observations;

    HttpLanguageModel(HttpClient http, Clock clock, URI endpoint, Duration timeout, ObservationRegistry observations) {
        this.http = Objects.requireNonNull(http, "http");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.observations = Objects.requireNonNull(observations, "observations");
    }

    /**
     * One vendor round trip, as a span under the narrate trace.
     *
     * <p>Tagged by provider and model rather than by alert: the question this answers is "which
     * model is slow", and a span per alert id would be a new time series per row.
     */
    @Override
    public final Completion complete(CompletionRequest request) {
        Objects.requireNonNull(request, "request");
        return Observation.createNotStarted(TapeObservation.NARRATE_PROVIDER, observations)
                .lowCardinalityKeyValue(TapeObservation.PROVIDER, provider())
                .lowCardinalityKeyValue(TapeObservation.MODEL, request.model().modelId())
                .observe(() -> send(request));
    }

    private Completion send(CompletionRequest request) {
        byte[] body = serialise(request);

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        authenticate(builder);

        long started = clock.nanoTime();
        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new LanguageModelException(provider() + " was unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            // Re-interrupt: the flag is how a shutdown reaches the rest of this thread, and
            // absorbing it here would leave the batch running after it was asked to stop.
            Thread.currentThread().interrupt();
            throw new LanguageModelException(provider() + " call was interrupted", e);
        }
        long latencyMillis = (clock.nanoTime() - started) / NANOS_PER_MILLI;

        if (response.statusCode() != 200) {
            throw new LanguageModelException(
                    provider() + " returned HTTP " + response.statusCode() + ": " + truncate(response.body()));
        }
        JsonNode parsed;
        try {
            parsed = mapper.readTree(response.body());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new LanguageModelException(provider() + " returned a body that is not JSON", e);
        }
        return read(parsed, latencyMillis);
    }

    private byte[] serialise(CompletionRequest request) {
        try {
            return mapper.writeValueAsBytes(requestBody(request));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // The body is built from strings and numbers this process just made; failing to
            // serialise it means the builder is wrong, not the vendor.
            throw new IllegalStateException("could not serialise a " + provider() + " request", e);
        }
    }

    /** Adds whatever this vendor calls a credential. */
    protected abstract void authenticate(HttpRequest.Builder builder);

    /** The request body, in this vendor's shape. */
    protected abstract ObjectNode requestBody(CompletionRequest request);

    /**
     * Pulls the text and the token counts out of a 200 response.
     *
     * @throws LanguageModelException when the reply carries no usable text -- a refusal, a
     *     truncation, or a shape this adapter does not recognise. Returning an empty completion
     *     instead would attach a blank narrative to an alert, which reads as "the model had
     *     nothing to say", a claim the vendor never made.
     */
    protected abstract Completion read(JsonNode response, long latencyMillis);

    /**
     * A required field, or a failure naming it.
     *
     * <p>Explicit rather than defaulting to zero: a token count silently read as zero is a call
     * that appears free on the cost dashboard, which is the one number this feature exists to get
     * right.
     */
    protected final long requiredLong(JsonNode node, String path) {
        JsonNode found = node;
        for (String segment : path.split("\\.")) {
            found = found == null ? null : found.get(segment);
        }
        if (found == null || !found.canConvertToLong()) {
            throw new LanguageModelException(provider() + " response had no numeric '" + path + "'");
        }
        return found.asLong();
    }

    protected final String textOrEmpty(JsonNode node, String field) {
        JsonNode found = node.get(field);
        return found == null || found.isNull() ? "" : found.asText();
    }

    private static String truncate(String body) {
        String flat = body.replace('\n', ' ').strip();
        return flat.length() <= ERROR_BODY_LIMIT ? flat : flat.substring(0, ERROR_BODY_LIMIT) + "...";
    }
}
