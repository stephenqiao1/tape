package dev.tape.engine.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.tape.engine.config.ApiCorsConfig;
import dev.tape.engine.model.SessionRef;
import dev.tape.engine.replay.FakeClock;
import dev.tape.engine.replay.Frame;
import dev.tape.engine.replay.InMemoryReplaySource;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.replay.SyntheticSession;
import dev.tape.engine.surveillance.SurveillanceConfig;
import dev.tape.engine.transport.FrameSink;
import dev.tape.engine.transport.ReplayOptions;
import dev.tape.engine.transport.ReplayRegistry;
import dev.tape.engine.transport.ReplayRunner;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The control endpoint, against a real {@link ReplayRegistry}.
 *
 * <p>Nothing is mocked. The registry, the runner and the replay engine are the production classes;
 * only the message storage is in memory and only the clock is fake. A test whose only assertion was
 * "a mock was called" would pass with the controller wired to nothing.
 *
 * <p>The tick interval is set to an hour so no tick ever fires during a test. Commands are queued
 * either way -- what is asserted here is the HTTP contract, and the fact that a command is applied
 * on the tick thread is {@code ReplaySessionTest}'s subject, not this one's.
 */
@WebMvcTest(ReplayCommandController.class)
@Import({ReplayCommandControllerTest.Beans.class, ApiCorsConfig.class})
class ReplayCommandControllerTest {

    private static final SessionRef REF = new SessionRef("TEST", LocalDate.of(2012, 6, 21));

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ReplayRegistry registry;

    private ReplayRunner runner;
    private String sessionId;

    @BeforeEach
    void openAReplay() {
        runner = registry.open(REF, new ReplayOptions(1.0, 10, false), new DiscardingSink(), reason -> {});
        sessionId = runner.sessionId();
    }

    @AfterEach
    void closeTheReplay() {
        runner.terminate("test finished");
    }

    @Test
    void acceptsPlayAndAnswersWithTheReplayState() throws Exception {
        mockMvc.perform(command("{\"command\":\"play\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.sessionId").value(sessionId))
                .andExpect(jsonPath("$.symbol").value("TEST"))
                .andExpect(jsonPath("$.sessionDate").value("2012-06-21"))
                .andExpect(jsonPath("$.speed").value(1.0))
                .andExpect(jsonPath("$.lastTimestampNanos").value(SyntheticSession.timestampOf(2_000)));
    }

    @Test
    void acceptsEveryDocumentedCommand() throws Exception {
        for (String body : new String[] {
            "{\"command\":\"play\"}",
            "{\"command\":\"pause\"}",
            "{\"command\":\"seek\",\"timestampNanos\":34200000000000}",
            "{\"command\":\"setSpeed\",\"speed\":25.5}",
            "{\"command\":\"step\",\"messages\":10}"
        }) {
            mockMvc.perform(command(body)).andExpect(status().isAccepted());
        }
    }

    @Test
    void treatsTheCommandNameAsCaseInsensitive() throws Exception {
        mockMvc.perform(command("{\"command\":\"setSpeed\",\"speed\":2}")).andExpect(status().isAccepted());
        mockMvc.perform(command("{\"command\":\"SETSPEED\",\"speed\":2}")).andExpect(status().isAccepted());
    }

    @Test
    void rejectsASeekWithNoTimestamp() throws Exception {
        // Not defaulted to zero: "seek to the open" and "seek, but I forgot to say where" are
        // different requests, and only one of them is a bug worth telling the caller about.
        mockMvc.perform(command("{\"command\":\"seek\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsAStepWithNoMessageCount() throws Exception {
        mockMvc.perform(command("{\"command\":\"step\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsASpeedOutsideTheSupportedRange() throws Exception {
        mockMvc.perform(command("{\"command\":\"setSpeed\",\"speed\":5000}")).andExpect(status().isBadRequest());
        mockMvc.perform(command("{\"command\":\"setSpeed\",\"speed\":0.001}")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsAnUnknownCommand() throws Exception {
        mockMvc.perform(command("{\"command\":\"rewind\"}")).andExpect(status().isBadRequest());
        mockMvc.perform(command("{}")).andExpect(status().isBadRequest());
    }

    @Test
    void answersNotFoundForAReplayThatIsNotRunning() throws Exception {
        mockMvc.perform(post("/api/replay/no-such-replay/command")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"command\":\"play\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/replay/no-such-replay")).andExpect(status().isNotFound());
    }

    @Test
    void answersNotFoundOnceTheConnectionHasClosed() throws Exception {
        runner.terminate("client disconnected");

        mockMvc.perform(command("{\"command\":\"play\"}")).andExpect(status().isNotFound());
    }

    @Test
    void reportsTheCurrentStateWithoutACommand() throws Exception {
        mockMvc.perform(get("/api/replay/" + sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessionId))
                .andExpect(jsonPath("$.state").value("STOPPED"))
                .andExpect(jsonPath("$.droppedFrames").value(0));
    }

    @Test
    void refusesFurtherCommandsOnceTheQueueIsFullRatherThanGrowingIt() throws Exception {
        // Nothing ticks in this test, so the queue never drains: the 65th command has nowhere to
        // go. A caller is told, rather than the replay quietly holding a heap of stale scrubbing.
        for (int i = 0; i < 64; i++) {
            mockMvc.perform(command("{\"command\":\"pause\"}")).andExpect(status().isAccepted());
        }
        mockMvc.perform(command("{\"command\":\"pause\"}")).andExpect(status().isTooManyRequests());
    }

    @Test
    void letsTheViewerOriginPreflightACommand() throws Exception {
        // The viewer is served from a different origin than the engine, so every command is a
        // cross-origin JSON POST and therefore a preflight. Without this the browser refuses the
        // request before sending it, and every transport control silently does nothing --
        // while the WebSocket, which is not subject to CORS, keeps streaming perfectly.
        mockMvc.perform(options("/api/replay/{sessionId}/command", sessionId)
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
    }

    @Test
    void refusesAnOriginThatIsNotOnTheAllowList() throws Exception {
        mockMvc.perform(options("/api/replay/{sessionId}/command", sessionId)
                        .header("Origin", "http://evil.example")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder command(String body) {
        return post("/api/replay/{sessionId}/command", sessionId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    @TestConfiguration
    static class Beans {

        /** An hour, so no tick fires while a test is running and every assertion is exact. */
        private static final long NO_TICKS_NANOS = 3_600_000_000_000L;

        @Bean
        ReplayConfig replayConfig() {
            return new ReplayConfig(
                    NO_TICKS_NANOS, 10, 50_000, 500, 20, ReplayConfig.MIN_SPEED, ReplayConfig.MAX_SPEED);
        }

        @Bean(destroyMethod = "close")
        ReplayRegistry replayRegistry(ReplayConfig config) {
            AtomicInteger ids = new AtomicInteger();
            return new ReplayRegistry(
                    session ->
                            new InMemoryReplaySource(SyntheticSession.messages(2_000), SyntheticSession.openingBook()),
                    new FakeClock(),
                    config,
                    SurveillanceConfig.defaults(),
                    () -> "replay-" + ids.incrementAndGet(),
                    8,
                    1);
        }
    }

    /** A client that reads everything instantly. Backpressure is not what this test is about. */
    private static final class DiscardingSink implements FrameSink {

        @Override
        public int offer(Frame frame) {
            return 0;
        }

        @Override
        public long droppedFrames() {
            return 0;
        }

        @Override
        public Throwable failure() {
            return null;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }
}
