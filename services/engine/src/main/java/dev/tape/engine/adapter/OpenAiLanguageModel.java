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
 * OpenAI's Chat Completions API.
 *
 * <p>The second provider exists so that {@code ModelRouter} spans vendors rather than models. That
 * is the property being demonstrated: moving a tier from one company to the other is a string in
 * {@code application.yml}, because nothing above {@link dev.tape.engine.narrative.LanguageModel}
 * knows which company answered.
 *
 * <h2>The wire shape this adapter depends on</h2>
 *
 * <p><b>Request</b> {@code POST /v1/chat/completions}, header
 * {@code Authorization: Bearer <key>}, body:
 *
 * <pre>{@code
 * {"model": "...", "max_completion_tokens": N,
 *  "messages": [{"role": "system", "content": "..."}, {"role": "user", "content": "..."}],
 *  "reasoning_effort": "low"}
 * }</pre>
 *
 * <p><b>Response</b> the reply is {@code choices[0].message.content}; token counts are
 * {@code usage.prompt_tokens} and {@code usage.completion_tokens}; {@code choices[0].finish_reason}
 * is checked first.
 *
 * <p>{@code max_completion_tokens} rather than the older {@code max_tokens}: on models that reason
 * before answering the two mean different things, and the newer name is the one that covers both.
 * {@code reasoning_effort} is sent only when {@link ModelSpec#effort()} is set, for the same reason
 * the Anthropic adapter gates its effort hint -- not every model accepts one.
 *
 * <p><b>These field names are taken from the documented Chat Completions shape rather than from a
 * live call, because this repository has no OpenAI credentials to make one with.</b> Nothing here
 * is exercised against the real service, and {@code docs/ai-architecture.md} says so where an
 * operator will read it before turning this on. They are listed above so that verifying them is a
 * five-minute job against the vendor's reference rather than an archaeology exercise.
 */
public final class OpenAiLanguageModel extends HttpLanguageModel {

    /** Matches {@link ModelSpec#provider()}. Written into {@code market.alerts}, so it is stable. */
    public static final String PROVIDER = "openai";

    private static final String DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions";

    private final String apiKey;

    public OpenAiLanguageModel(
            HttpClient http,
            Clock clock,
            String apiKey,
            String baseUrl,
            Duration timeout,
            ObservationRegistry observations) {
        super(http, clock, URI.create(endpointOf(baseUrl)), timeout, observations);
        this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("an OpenAI client with no API key would fail on every call");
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
        builder.header("authorization", "Bearer " + apiKey);
    }

    @Override
    protected ObjectNode requestBody(CompletionRequest request) {
        ModelSpec model = request.model();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model.modelId());
        body.put("max_completion_tokens", model.maxOutputTokens());

        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", request.system());
        messages.addObject().put("role", "user").put("content", request.userPrompt());

        if (model.hasEffort()) {
            body.put("reasoning_effort", model.effort());
        }
        return body;
    }

    @Override
    protected Completion read(JsonNode response, long latencyMillis) {
        JsonNode choices = response.get("choices");
        if (!(choices instanceof ArrayNode array) || array.isEmpty()) {
            throw new LanguageModelException(PROVIDER + " returned no choices");
        }
        JsonNode choice = array.get(0);
        String finishReason = textOrEmpty(choice, "finish_reason");
        JsonNode message = choice.get("message");
        String text = message == null ? "" : textOrEmpty(message, "content");

        if (text.isBlank()) {
            // "length" here means the reply was cut off before any text survived -- on a reasoning
            // model, the whole budget went on reasoning. Distinguished from a filtered or refused
            // reply because the fix is different: raise maxOutputTokens rather than rewrite the
            // prompt.
            String why = "length".equals(finishReason)
                    ? "the reply hit max_completion_tokens before producing text"
                    : "no message content (finish_reason: " + (finishReason.isEmpty() ? "absent" : finishReason) + ")";
            throw new LanguageModelException(PROVIDER + " returned no usable text: " + why);
        }
        return new Completion(
                text,
                requiredLong(response, "usage.prompt_tokens"),
                requiredLong(response, "usage.completion_tokens"),
                latencyMillis);
    }
}
