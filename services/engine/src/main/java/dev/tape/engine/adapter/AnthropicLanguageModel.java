package dev.tape.engine.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tape.engine.narrative.Completion;
import dev.tape.engine.narrative.CompletionRequest;
import dev.tape.engine.narrative.LanguageModelException;
import dev.tape.engine.narrative.ModelSpec;
import dev.tape.engine.port.Clock;
import io.micrometer.observation.ObservationRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Objects;

/**
 * Anthropic's Messages API.
 *
 * <h2>The wire shape this adapter depends on</h2>
 *
 * <p>Written out because {@code AGENTS.md} §5 forbids accepting a vendor field name because it
 * looked plausible, and because a reviewer checking this against the vendor's documentation should
 * not have to read the code to find out what to check.
 *
 * <p><b>Request</b> {@code POST /v1/messages}, headers {@code x-api-key} and
 * {@code anthropic-version: 2023-06-01}, body:
 *
 * <pre>{@code
 * {"model": "...", "max_tokens": N, "system": "...",
 *  "messages": [{"role": "user", "content": "..."}],
 *  "output_config": {"effort": "low"}}
 * }</pre>
 *
 * <p><b>Response</b> {@code content} is an array of blocks; the reply is the concatenation of the
 * blocks whose {@code type} is {@code text}, read from their {@code text} field. Token counts are
 * {@code usage.input_tokens} and {@code usage.output_tokens}. {@code stop_reason} is checked
 * before the content is read.
 *
 * <h2>Two things worth knowing before changing the model</h2>
 *
 * <ul>
 *   <li>{@code output_config.effort} is not accepted by every model -- some reject the parameter
 *       outright. It is therefore configuration ({@link ModelSpec#effort()}), sent only when set,
 *       and the shipped defaults leave it off for the cheap tier and at {@code low} for the
 *       frontier one.
 *   <li>{@code max_tokens} caps reasoning <em>and</em> reply together on models that think before
 *       answering. A ceiling sized for a four-sentence narrative will truncate one of those
 *       models into a reply with no text in it at all -- which is why that case is an exception
 *       here rather than an empty narrative, and why the frontier tier's default ceiling is far
 *       above its expected output.
 * </ul>
 *
 * <p>{@code stop_reason: "refusal"} is a normal 200 response, not an error status. Treating it as
 * a failure is right: there is no text, and the reviewer should be told the model declined rather
 * than shown a blank.
 */
public final class AnthropicLanguageModel extends HttpLanguageModel {

    /** Matches {@link ModelSpec#provider()}. Written into {@code market.alerts}, so it is stable. */
    public static final String PROVIDER = "anthropic";

    private static final String DEFAULT_ENDPOINT = "https://api.anthropic.com/v1/messages";

    /** The API version header. Pinned: this adapter is written against this version's shapes. */
    private static final String API_VERSION = "2023-06-01";

    private final String apiKey;

    public AnthropicLanguageModel(
            HttpClient http,
            Clock clock,
            String apiKey,
            String baseUrl,
            Duration timeout,
            ObservationRegistry observations) {
        super(http, clock, URI.create(endpointOf(baseUrl)), timeout, observations);
        this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("an Anthropic client with no API key would fail on every call");
        }
    }

    private static String endpointOf(String baseUrl) {
        return baseUrl == null || baseUrl.isBlank() ? DEFAULT_ENDPOINT : baseUrl;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    protected void authenticate(HttpRequest.Builder builder) {
        builder.header("x-api-key", apiKey).header("anthropic-version", API_VERSION);
    }

    @Override
    protected ObjectNode requestBody(CompletionRequest request) {
        ModelSpec model = request.model();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model.modelId());
        body.put("max_tokens", model.maxOutputTokens());
        body.put("system", request.system());

        ObjectNode message = mapper.createObjectNode();
        message.put("role", "user");
        message.put("content", request.userPrompt());
        body.putArray("messages").add(message);

        if (model.hasEffort()) {
            body.putObject("output_config").put("effort", model.effort());
        }
        return body;
    }

    @Override
    protected Completion read(JsonNode response, long latencyMillis) {
        String stopReason = textOrEmpty(response, "stop_reason");
        if ("refusal".equals(stopReason)) {
            JsonNode details = response.get("stop_details");
            String category = details == null ? "" : " (" + textOrEmpty(details, "category") + ")";
            throw new LanguageModelException(PROVIDER + " declined to answer" + category);
        }

        StringBuilder text = new StringBuilder();
        JsonNode content = response.get("content");
        if (content instanceof ArrayNode blocks) {
            for (JsonNode block : blocks) {
                if ("text".equals(textOrEmpty(block, "type"))) {
                    text.append(textOrEmpty(block, "text"));
                }
            }
        }
        if (text.toString().isBlank()) {
            throw new LanguageModelException(PROVIDER + " returned no text block (stop_reason: "
                    + (stopReason.isEmpty() ? "absent" : stopReason) + ")");
        }
        // Reads input_tokens only. This adapter never sends cache_control, so the cache token
        // fields are always zero; enabling prompt caching means teaching ModelSpec cache-read and
        // cache-write prices, not just reading two more fields here.
        return new Completion(
                text.toString(),
                requiredLong(response, "usage.input_tokens"),
                requiredLong(response, "usage.output_tokens"),
                latencyMillis);
    }
}
