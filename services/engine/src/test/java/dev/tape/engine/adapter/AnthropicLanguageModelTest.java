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
 * The Anthropic adapter against a real socket.
 *
 * <p>What is worth testing here is not the happy path in the abstract but the specific wire shape
 * this adapter was written against, because that shape came from a vendor's documentation rather
 * than from a compiler. {@code AGENTS.md} §5 forbids accepting a field name because it looked
 * plausible; these tests are what makes the assumption legible enough to check.
 */
class AnthropicLanguageModelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** With an effort hint, as the frontier tier ships. */
    private static final ModelSpec OPUS =
            new ModelSpec("anthropic", "claude-opus-5", 5_000_000L, 25_000_000L, 2_000, "low");

    /** Without one -- some models reject the parameter outright. */
    private static final ModelSpec HAIKU =
            new ModelSpec("anthropic", "claude-haiku-4-5", 1_000_000L, 5_000_000L, 400, "");

    private static final String OK_BODY =
            """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5",
             "stop_reason":"end_turn",
             "content":[{"type":"text","text":"Four bids were placed and three were cancelled."}],
             "usage":{"input_tokens":1234,"output_tokens":56}}""";

    private static CompletionRequest request(ModelSpec model) {
        return new CompletionRequest(model, "You explain alerts.", "ALERT\n  detector: layering\n");
    }

    private static AnthropicLanguageModel clientFor(StubHttpEndpoint endpoint, long stepNanos) {
        return new AnthropicLanguageModel(
                HttpClient.newHttpClient(),
                new StubHttpEndpoint.SteppingClock(stepNanos),
                "sk-ant-test",
                endpoint.url(),
                TIMEOUT,
                ObservationRegistry.NOOP);
    }

    // --- the request -------------------------------------------------------------------

    @Test
    void sendsTheDocumentedMessagesApiShape() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(endpoint, 0L).complete(request(OPUS));

            JsonNode body = MAPPER.readTree(endpoint.requestBody());
            assertThat(body.get("model").asText()).isEqualTo("claude-opus-5");
            assertThat(body.get("max_tokens").asInt()).isEqualTo(2_000);
            assertThat(body.get("system").asText()).isEqualTo("You explain alerts.");
            assertThat(body.get("messages")).hasSize(1);
            assertThat(body.get("messages").get(0).get("role").asText()).isEqualTo("user");
            assertThat(body.get("messages").get(0).get("content").asText()).contains("detector: layering");
        }
    }

    @Test
    void authenticatesWithTheApiKeyHeaderAndPinsTheApiVersion() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(endpoint, 0L).complete(request(OPUS));

            assertThat(endpoint.header("x-api-key")).isEqualTo("sk-ant-test");
            assertThat(endpoint.header("anthropic-version")).isEqualTo("2023-06-01");
            assertThat(endpoint.header("content-type")).isEqualTo("application/json");
        }
    }

    /** Configuration, not inference: an adapter cannot know which models accept the parameter. */
    @Test
    void sendsAnEffortHintOnlyWhenTheModelCarriesOne() throws Exception {
        try (StubHttpEndpoint withEffort = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(withEffort, 0L).complete(request(OPUS));
            assertThat(MAPPER.readTree(withEffort.requestBody())
                            .get("output_config")
                            .get("effort")
                            .asText())
                    .isEqualTo("low");
        }
        try (StubHttpEndpoint without = StubHttpEndpoint.responding(200, OK_BODY)) {
            clientFor(without, 0L).complete(request(HAIKU));
            assertThat(MAPPER.readTree(without.requestBody()).has("output_config"))
                    .isFalse();
        }
    }

    // --- the response ------------------------------------------------------------------

    @Test
    void readsTheTextBlocksAndTheVendorsOwnTokenCounts() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            Completion completion = clientFor(endpoint, 0L).complete(request(OPUS));

            assertThat(completion.text()).isEqualTo("Four bids were placed and three were cancelled.");
            assertThat(completion.inputTokens()).isEqualTo(1_234L);
            assertThat(completion.outputTokens()).isEqualTo(56L);
        }
    }

    /** Reasoning blocks are not text and must not end up in a narrative. */
    @Test
    void concatenatesTextBlocksAndIgnoresEveryOtherBlockType() throws Exception {
        String mixed =
                """
                {"stop_reason":"end_turn",
                 "content":[{"type":"thinking","thinking":""},
                            {"type":"text","text":"Four bids "},
                            {"type":"text","text":"were placed."}],
                 "usage":{"input_tokens":10,"output_tokens":2}}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, mixed)) {
            assertThat(clientFor(endpoint, 0L).complete(request(OPUS)).text()).isEqualTo("Four bids were placed.");
        }
    }

    @Test
    void measuresTheRoundTripWithTheInjectedClock() throws Exception {
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, OK_BODY)) {
            // Two readings, 250 ms apart: before the send and after it.
            Completion completion = clientFor(endpoint, 250_000_000L).complete(request(OPUS));

            assertThat(completion.latencyMillis()).isEqualTo(250L);
        }
    }

    // --- failures ----------------------------------------------------------------------

    /** A refusal is a 200 with no text, and the reviewer should be told rather than shown a blank. */
    @Test
    void treatsARefusalAsAFailureRatherThanAnEmptyNarrative() {
        String refused =
                """
                {"stop_reason":"refusal","stop_details":{"type":"refusal","category":"cyber"},
                 "content":[],"usage":{"input_tokens":10,"output_tokens":0}}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, refused)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(OPUS)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("declined to answer")
                    .hasMessageContaining("cyber");
        }
    }

    /**
     * A reply that spent its whole budget reasoning arrives as a 200 with no text block. Failing
     * here says "raise max_tokens"; returning an empty narrative would say "the model had nothing
     * to say about this", which the vendor never claimed.
     */
    @Test
    void failsWhenTheReplyWasTruncatedBeforeAnyTextSurvived() {
        String truncated =
                """
                {"stop_reason":"max_tokens","content":[],"usage":{"input_tokens":10,"output_tokens":2000}}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, truncated)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(OPUS)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("no text block")
                    .hasMessageContaining("max_tokens");
        }
    }

    @Test
    void reportsANonSuccessStatusWithEnoughOfTheBodyToIdentifyIt() {
        try (StubHttpEndpoint endpoint =
                StubHttpEndpoint.responding(429, "{\"error\":{\"type\":\"rate_limit_error\"}}")) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(OPUS)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("HTTP 429")
                    .hasMessageContaining("rate_limit_error");
        }
    }

    /** A missing token count would appear on the cost dashboard as a free call. */
    @Test
    void failsRatherThanCostingACallWithNoUsageReport() {
        String noUsage =
                """
                {"stop_reason":"end_turn","content":[{"type":"text","text":"Something happened."}]}""";
        try (StubHttpEndpoint endpoint = StubHttpEndpoint.responding(200, noUsage)) {
            assertThatThrownBy(() -> clientFor(endpoint, 0L).complete(request(OPUS)))
                    .isInstanceOf(LanguageModelException.class)
                    .hasMessageContaining("usage.input_tokens");
        }
    }

    @Test
    void reportsAnUnreachableEndpointRatherThanHanging() {
        // Bound, then immediately closed: the port is free and nothing is listening.
        StubHttpEndpoint closed = StubHttpEndpoint.responding(200, OK_BODY);
        String url = closed.url();
        closed.close();

        AnthropicLanguageModel client = new AnthropicLanguageModel(
                HttpClient.newHttpClient(),
                new StubHttpEndpoint.SteppingClock(0L),
                "sk-ant-test",
                url,
                TIMEOUT,
                ObservationRegistry.NOOP);

        assertThatThrownBy(() -> client.complete(request(OPUS)))
                .isInstanceOf(LanguageModelException.class)
                .hasMessageContaining("unreachable");
    }

    @Test
    void refusesToBeConstructedWithoutACredential() {
        assertThatThrownBy(() -> new AnthropicLanguageModel(
                        HttpClient.newHttpClient(),
                        new StubHttpEndpoint.SteppingClock(0L),
                        "",
                        "",
                        TIMEOUT,
                        ObservationRegistry.NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no API key");
    }
}
