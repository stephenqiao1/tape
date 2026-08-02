package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tape.engine.narrative.Completion;
import dev.tape.engine.narrative.CompletionRequest;
import dev.tape.engine.narrative.LanguageModelException;
import dev.tape.engine.narrative.ModelSpec;
import io.micrometer.observation.ObservationRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * The OpenAI adapter against a real socket.
 *
 * <p>The same tests as the Anthropic adapter's, against a different wire shape, which is the
 * point: the two vendors disagree about where the text lives, what the token counts are called and
 * how a credential is presented, and nothing above
 * {@link dev.tape.engine.narrative.LanguageModel} knows about any of it.
 *
 * <p><b>These field names come from the documented Chat Completions shape, not from a live call</b>
 * -- this repository has no OpenAI credentials to make one with. That is stated on the adapter and
 * in {@code docs/ai-architecture.md} as well. What these tests establish is that the adapter reads
 * what it says it reads; whether that matches the vendor today is a five-minute check against
 * their reference, which is why the shape is written out rather than left implicit in the code.
 */
class OpenAiLanguageModelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final ModelSpec REASONING =
            new ModelSpec("openai", "a-reasoning-model", 2_000_000L, 8_000_000L, 2_000, "low");

    private static final ModelSpec PLAIN = new ModelSpec("openai", "a-small-model", 150_000L, 600_000L, 400, "");

    private static final String OK_BODY =
            """
            {"id":"chatcmpl-1","object":"chat.completion",
             "choices":[{"index":0,"finish_reason":"stop",
                         "message":{"role":"assistant","content":"Four bids were placed and three cancelled."}}],
             "usage":{"prompt_tokens":1234,"completion_tokens":56,"total_tokens":1290}}""";

    private static CompletionRequest request(ModelSpec model) {
        return new CompletionRequest(model, "You explain alerts.", "ALERT\n  detector: layering\n");
    }

    private static OpenAiLanguageModel clientFor(StubHttpEndpoint endpoint, long stepNanos) {
        return new OpenAiLanguageModel(
                HttpClient.newHttpClient(),
                new StubHttpEndpoint.SteppingClock(stepNanos),
                "sk-openai-test",
                endpoint.url(),
                TIMEOUT,
                ObservationRegistry.NOOP);
    }

    // --- the request -------------------------------------------------------------------

    @Test
    void sendsTheSystemAndUserPromptAsTwoMessages() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(endpoint, 0L).complete(request(REASONING));

            JsonNode body = MAPPER.readTree(endpoint.requestBody());
            assertThat(body.get("model").asText()).isEqualTo("a-reasoning-model");
            assertThat(body.get("messages")).hasSize(2);
            assertThat(body.get("messages").get(0).get("role").asText()).isEqualTo("system");
            assertThat(body.get("messages").get(0).get("content").asText()).isEqualTo("You explain alerts.");
            assertThat(body.get("messages").get(1).get("role").asText()).isEqualTo("user");
            assertThat(body.get("messages").get(1).get("content").asText()).contains("detector: layering");
        }
    }

    /**
     * {@code max_completion_tokens}, not {@code max_tokens}.
     *
     * <p>On a model that reasons before answering the two mean different things, and the newer
     * name is the one that covers both -- the same trap the Anthropic side has with its own
     * ceiling.
     */
    @Test
    void capsTheReplyWithMaxCompletionTokens() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(endpoint, 0L).complete(request(REASONING));

            JsonNode body = MAPPER.readTree(endpoint.requestBody());
            assertThat(body.get("max_completion_tokens").asInt()).isEqualTo(2_000);
            assertThat(body.has("max_tokens")).isFalse();
        }
    }

    @Test
    void authenticatesWithABearerToken() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(endpoint, 0L).complete(request(REASONING));

            assertThat(endpoint.header("authorization")).isEqualTo("Bearer sk-openai-test");
        }
    }

    @Test
    void sendsAnEffortHintOnlyWhenTheModelCarriesOne() throws Exception {
        try (StubHttpEndpoint withEffort = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(withEffort, 0L).complete(request(REASONING));
            assertThat(MAPPER.readTree(withEffort.requestBody())
                            .get("reasoning_effort")
                            .asText())
                    .isEqualTo("low");
        }
        try (StubHttpEndpoint without = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(without, 0L).complete(request(PLAIN));
            assertThat(MAPPER.readTree(without.requestBody()).has("reasoning_effort"))
                    .isFalse();
        }
    }

    // --- the response ------------------------------------------------------------------

    @Test
    void readsTheFirstChoiceAndTheVendorsOwnTokenCounts() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            Completion completion = clientFor(endpoint, 400_000_000L).complete(request(REASONING));

            assertThat(completion.text()).isEqualTo("Four bids were placed and three cancelled.");
            assertThat(completion.inputTokens()).isEqualTo(1_234L);
            assertThat(completion.outputTokens()).isEqualTo(56L);
            assertThat(completion.latencyMillis()).isEqualTo(400L);
        }
    }

    // --- failures ----------------------------------------------------------------------

    /** Distinguished from a refusal because the fix differs: raise the ceiling, not the prompt. */
    @Test
    void saysSoWhenTheBudgetWentOnReasoningAndNoTextSurvived() {
        String truncated =
                """
                {"choices":[{"index":0,"finish_reason":"length","message":{"role":"assistant","content":null}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":2000}}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, truncated)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(REASONING)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("hit max_completion_tokens");
        }
    }

    @Test
    void failsOnAFilteredOrEmptyReply() {
        String filtered =
                """
                {"choices":[{"index":0,"finish_reason":"content_filter","message":{"role":"assistant","content":""}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":0}}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, filtered)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(REASONING)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("content_filter");
        }
    }

    @Test
    void failsWhenThereAreNoChoicesAtAll() {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, "{\"choices\":[]}")) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(REASONING)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("no choices");
        }
    }

    @Test
    void failsRatherThanCostingACallWithNoUsageReport() {
        String noUsage =
                """
                {"choices":[{"index":0,"finish_reason":"stop","message":{"content":"Something happened."}}]}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, noUsage)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(REASONING)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("usage.prompt_tokens");
        }
    }

    @Test
    void reportsANonSuccessStatus() {
        try (StubHttpEndpoint endpoint =
                StubHttpEndpoint.responding(401, "{\"error\":{\"message\":\"invalid api key\"}}")) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(REASONING)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("HTTP 401")
                    .hasMessageContaining("invalid api key");
        }
    }

    /** The whole reason two adapters exist: they answer to different names. */
    @Test
    void answersToItsOwnProviderName() {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            assertThat(clientFor(endpoint, 0L).provider()).isEqualTo("openai");
        }
    }
}
