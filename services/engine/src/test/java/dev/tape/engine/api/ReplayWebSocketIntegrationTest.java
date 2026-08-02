package dev.tape.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tape.engine.port.ReplaySourceFactory;
import dev.tape.engine.replay.InMemoryReplaySource;
import dev.tape.engine.replay.SyntheticSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

/**
 * A real WebSocket client, over a real socket, against the running application.
 *
 * <p>Everything else about the replay is asserted exactly, against a clock the test owns.
 * <em>This</em> test is about the wire: that the endpoint accepts a connection, that frames are
 * framed and parseable, that the REST control endpoint reaches the replay behind the socket, and
 * that a backward seek does not disturb the frame sequence. Those are the things a unit test cannot
 * see, and they are all it asserts.
 *
 * <p>It therefore waits on conditions -- with deadlines, failing loudly rather than passing slowly.
 * It does not sleep, and it asserts no frame counts: a count over a real socket would be a
 * flaky test dressed up as a precise one.
 *
 * <p>The client is {@link java.net.http.WebSocket} from the JDK, not a Spring one, so what is
 * exercised is the protocol rather than a matched pair of Spring abstractions.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            // Nothing here reads the database; the session is served from memory.
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
            "tape.replay.tick-interval=10ms",
            "tape.replay.state-interval-ticks=5"
        })
@Import(ReplayWebSocketIntegrationTest.InMemorySessions.class)
class ReplayWebSocketIntegrationTest {

    private static final long FIRST_NANOS = SyntheticSession.timestampOf(1);
    private static final long ONE_SECOND_NANOS = 1_000_000_000L;
    private static final long PLAY_FOR_NANOS = 5 * ONE_SECOND_NANOS;
    private static final long AWAIT_SECONDS = 30L;

    /** 20x, so five session seconds take a quarter of a second and the session outlasts the test. */
    private static final String SPEED = "20";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<String> incoming = new LinkedBlockingQueue<>();
    private final List<JsonNode> received = new ArrayList<>();

    private WebSocket socket;

    @BeforeEach
    void connect() {
        socket = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(
                        URI.create("ws://localhost:" + port + "/ws/replay/TEST/2012-06-21?speed=" + SPEED
                                + "&autoplay=false"),
                        new CollectingListener(incoming))
                .join();
    }

    @AfterEach
    void disconnect() {
        if (socket != null) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "test finished");
        }
    }

    @Test
    void connectsPlaysSeeksBackwardsAndKeepsItsFrameSequenceMonotonic() {
        // On connect: a full book, then the state carrying the id everything else is addressed by.
        JsonNode snapshot = awaitFrame(is("SNAPSHOT"), "the opening snapshot");
        assertThat(snapshot.get("bids")).isNotEmpty();
        assertThat(snapshot.get("asks")).isNotEmpty();
        assertThat(snapshot.get("depth").asInt()).isEqualTo(10);

        JsonNode opening = awaitFrame(is("STATE"), "the opening state");
        String sessionId = opening.get("sessionId").asText();
        assertThat(sessionId).isNotBlank();
        assertThat(opening.get("state").asText()).isEqualTo("STOPPED");
        assertThat(opening.get("positionNanos").asLong()).isEqualTo(FIRST_NANOS);

        // Play five seconds of session time. The REST endpoint reaches a socket it has no other
        // handle on, which is the whole reason the session id is in the first frame.
        assertThat(command(sessionId, "{\"command\":\"play\"}").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        long fiveSecondsIn = FIRST_NANOS + PLAY_FOR_NANOS;
        JsonNode played = awaitFrame(
                frame -> frame.get("sessionTimestampNanos").asLong() >= fiveSecondsIn, "five session seconds");
        assertThat(played.get("sessionTimestampNanos").asLong()).isGreaterThanOrEqualTo(fiveSecondsIn);
        assertThat(received).anyMatch(is("DELTA"));
        assertThat(received).anyMatch(is("TRADES"));

        // Now go backwards. A client cannot patch its way across a seek, so this must arrive as a
        // full book rather than a delta.
        long backTo = FIRST_NANOS + ONE_SECOND_NANOS;
        int framesBeforeSeek = received.size();
        assertThat(command(sessionId, "{\"command\":\"seek\",\"timestampNanos\":" + backTo + "}")
                        .getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        JsonNode resync = awaitFrame(
                frame -> is("SNAPSHOT").test(frame)
                        && frame.get("sessionTimestampNanos").asLong() == backTo,
                "a snapshot at the seek target");
        assertThat(resync.get("sessionTimestampNanos").asLong()).isEqualTo(backTo);

        // The point of the whole test: session time went backwards, and the frame sequence did not.
        assertThat(resync.get("frameSeq").asLong())
                .isGreaterThan(
                        received.get(framesBeforeSeek - 1).get("frameSeq").asLong());
        assertThat(resync.get("sessionTimestampNanos").asLong())
                .isLessThan(received.get(framesBeforeSeek - 1)
                        .get("sessionTimestampNanos")
                        .asLong());

        assertFrameSequenceIsMonotonic();
    }

    @Test
    void refusesASessionThatWasNeverIngested() {
        // The in-memory factory serves any symbol, so this exercises the path a bad date takes:
        // the socket is closed with a reason instead of streaming an empty book.
        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        WebSocket bad = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(
                        URI.create("ws://localhost:" + port + "/ws/replay/TEST/not-a-date"),
                        new CollectingListener(messages))
                .join();
        try {
            assertThat(poll(messages))
                    .as("a replay that cannot open sends no frames")
                    .isNull();
        } finally {
            bad.abort();
        }
    }

    @Test
    void refusesASpeedOutsideTheSupportedRangeAtConnectTime() {
        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        WebSocket bad = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(
                        URI.create("ws://localhost:" + port + "/ws/replay/TEST/2012-06-21?speed=99999"),
                        new CollectingListener(messages))
                .join();
        try {
            assertThat(poll(messages)).isNull();
        } finally {
            bad.abort();
        }
    }

    /**
     * A browser from an origin that is not on the allow-list does not get a socket.
     *
     * <p>The check that matters most, because it is the only one guarding this endpoint from a
     * page the user did not open. A WebSocket handshake is <em>not</em> subject to CORS -- the
     * browser sends it and reads the reply regardless -- so the {@code Origin} header has to be
     * checked by the server or it is not checked at all. That asymmetry is exactly how this can
     * look fine while being open: the REST surface would refuse the same page and the socket would
     * not.
     *
     * <p>See {@code docs/security.md}.
     */
    @Test
    void refusesAWebSocketFromAnOriginThatIsNotAllowed() {
        BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        // The status is on the handshake exception's response, not in its message -- asserting on
        // the message would pass for any handshake failure, including the endpoint being absent.
        assertThatThrownBy(() -> HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .header("Origin", "http://evil.example")
                        .buildAsync(
                                URI.create("ws://localhost:" + port + "/ws/replay/TEST/2012-06-21"),
                                new CollectingListener(messages))
                        .join())
                .as("the handshake must be refused before a replay is opened")
                .hasCauseInstanceOf(WebSocketHandshakeException.class)
                .extracting(throwable -> ((WebSocketHandshakeException) throwable.getCause())
                        .getResponse()
                        .statusCode())
                .isEqualTo(HttpStatus.FORBIDDEN.value());

        assertThat(poll(messages)).as("a refused handshake sends no frames").isNull();
    }

    /**
     * The allow-listed origin still works.
     *
     * <p>Without this the test above would pass just as well against an endpoint that refused
     * everybody, which is a different bug and not one anybody would notice until the viewer broke.
     */
    @Test
    void acceptsAWebSocketFromTheAllowedOrigin() {
        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        WebSocket allowed = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .header("Origin", "http://localhost:5173")
                .buildAsync(
                        URI.create("ws://localhost:" + port + "/ws/replay/TEST/2012-06-21"),
                        new CollectingListener(messages))
                .join();
        try {
            assertThat(poll(messages))
                    .as("the allow-listed origin must still be served")
                    .isNotNull();
        } finally {
            allowed.abort();
        }
    }

    private void assertFrameSequenceIsMonotonic() {
        assertThat(received).hasSizeGreaterThan(5);
        long previous = 0;
        for (JsonNode frame : received) {
            long frameSeq = frame.get("frameSeq").asLong();
            assertThat(frameSeq)
                    .as(
                            "frame %s must not repeat or go backwards",
                            frame.get("type").asText())
                    .isGreaterThan(previous);
            previous = frameSeq;
            assertThat(frame.get("type").asText()).isIn("SNAPSHOT", "DELTA", "TRADES", "ALERT", "STATE");
        }
    }

    private ResponseEntity<String> command(String sessionId, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(
                "/api/replay/" + sessionId + "/command", new HttpEntity<>(body, headers), String.class);
    }

    private static Predicate<JsonNode> is(String type) {
        return frame -> type.equals(frame.get("type").asText());
    }

    /**
     * Reads frames until one matches, keeping every frame it passed over.
     *
     * <p>Keeping them is what makes the monotonicity assertion meaningful: it covers the whole
     * stream in arrival order, not the handful the test happened to look at.
     */
    private JsonNode awaitFrame(Predicate<JsonNode> match, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            String raw = poll(incoming);
            if (raw == null) {
                continue;
            }
            JsonNode frame = parse(raw);
            received.add(frame);
            if (match.test(frame)) {
                return frame;
            }
        }
        throw new AssertionError("waited " + AWAIT_SECONDS + "s for " + what + "; saw " + received.size()
                + " frames, last was " + (received.isEmpty() ? "none" : received.get(received.size() - 1)));
    }

    private static String poll(BlockingQueue<String> queue) {
        try {
            return queue.poll(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a frame", e);
        }
    }

    private JsonNode parse(String raw) {
        try {
            return json.readTree(raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AssertionError("the endpoint sent something that is not JSON: " + raw, e);
        }
    }

    /** Reassembles WebSocket text messages, which may arrive in fragments, into whole frames. */
    private record CollectingListener(BlockingQueue<String> frames) implements WebSocket.Listener {

        private static final ThreadLocal<StringBuilder> PARTIAL = ThreadLocal.withInitial(StringBuilder::new);

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            StringBuilder partial = PARTIAL.get();
            partial.append(data);
            if (last) {
                frames.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }
    }

    @TestConfiguration
    static class InMemorySessions {

        /**
         * Serves the synthetic session for any symbol and date, so the test does not need Docker
         * or a loaded database to exercise the transport.
         */
        @Bean
        @Primary
        ReplaySourceFactory inMemoryReplaySourceFactory() {
            return session ->
                    new InMemoryReplaySource(SyntheticSession.messages(12_000), SyntheticSession.openingBook());
        }

        /**
         * Never connected. {@code PersistenceConfig} needs a {@link DataSource} to construct its
         * adapters, and this test replaces the thing that would have used them.
         */
        @Bean
        DataSource dataSource() {
            return new SimpleDriverDataSource(
                    new org.postgresql.Driver(), "jdbc:postgresql://127.0.0.1:1/unused", "unused", "unused");
        }
    }
}
