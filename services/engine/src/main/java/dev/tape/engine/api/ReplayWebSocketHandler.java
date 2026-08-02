package dev.tape.engine.api;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.replay.FrameCodec;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.transport.BufferedFrameSink;
import dev.tape.engine.transport.FrameWriter;
import dev.tape.engine.transport.ReplayCapacityException;
import dev.tape.engine.transport.ReplayOptions;
import dev.tape.engine.transport.ReplayRegistry;
import dev.tape.engine.transport.ReplayRunner;
import java.io.IOException;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * {@code /ws/replay/{symbol}/{date}} -- one replay per connection.
 *
 * <p>Thin by design: parse the path and query, build a sink over the socket, hand both to {@link
 * ReplayRegistry}, and get out of the way. Nothing here knows what a frame contains.
 *
 * <p>Query parameters, all optional:
 *
 * <ul>
 *   <li>{@code speed} -- initial rate, default 1.0
 *   <li>{@code depth} -- book levels per side, default from configuration
 *   <li>{@code autoplay} -- default true, so {@code websocat} shows a session running rather than
 *       one snapshot and silence
 * </ul>
 *
 * <p>Control does not arrive here. Inbound messages are ignored: commands go to {@code POST
 * /api/replay/{sessionId}/command}, and the id to use is in the first STATE frame. One direction in
 * one place beats two half-implemented ones.
 */
@Component
public final class ReplayWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ReplayWebSocketHandler.class);

    /** Where the runner is parked for {@code afterConnectionClosed} to find. */
    private static final String RUNNER_ATTRIBUTE = "tape.replay.runner";

    /** A WebSocket close reason is capped at 123 bytes by the protocol; stay well inside it. */
    private static final int MAX_CLOSE_REASON_CHARS = 100;

    /** Venue tickers. Deliberately strict -- anything else is a typo or an attempt at something. */
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9.\\-]{1,16}");

    private static final int MAX_DEPTH = 50;

    private final ReplayRegistry registry;
    private final FrameCodec codec;
    private final ReplayConfig config;
    private final int queueCapacityFrames;

    public ReplayWebSocketHandler(
            ReplayRegistry registry,
            FrameCodec codec,
            ReplayConfig config,
            @Value("${tape.replay.queue-capacity-frames:256}") int queueCapacityFrames) {
        this.registry = registry;
        this.codec = codec;
        this.config = config;
        this.queueCapacityFrames = queueCapacityFrames;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) {
        URI uri = socket.getUri();
        if (uri == null) {
            closeQuietly(socket, CloseStatus.SERVER_ERROR.withReason("no request URI"));
            return;
        }

        SessionRef session;
        ReplayOptions options;
        try {
            session = parseSession(uri);
            options = parseOptions(uri);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            closeQuietly(socket, CloseStatus.BAD_DATA.withReason(reason(e.getMessage())));
            return;
        }

        BufferedFrameSink sink = new BufferedFrameSink(socket.getId(), writerFor(socket), queueCapacityFrames);
        sink.start();
        try {
            ReplayRunner runner = registry.open(
                    session,
                    options,
                    sink,
                    terminationReason ->
                            closeQuietly(socket, CloseStatus.NORMAL.withReason(reason(terminationReason))));
            socket.getAttributes().put(RUNNER_ATTRIBUTE, runner);
        } catch (ReplayCapacityException e) {
            sink.close();
            closeQuietly(socket, CloseStatus.SERVICE_OVERLOAD.withReason(reason(e.getMessage())));
        } catch (NoSuchElementException e) {
            // Nothing ingested for that symbol and date. An empty replay would look like a day
            // on which the symbol did not trade, which is a different and much worse answer.
            sink.close();
            closeQuietly(socket, CloseStatus.NOT_ACCEPTABLE.withReason(reason(e.getMessage())));
        } catch (RuntimeException e) {
            log.error("could not open a replay for {}", session, e);
            sink.close();
            closeQuietly(socket, CloseStatus.SERVER_ERROR.withReason(reason(e.getMessage())));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        Object runner = socket.getAttributes().remove(RUNNER_ATTRIBUTE);
        if (runner instanceof ReplayRunner replay) {
            replay.terminate("connection closed: " + status.getCode());
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        log.debug(
                "ignoring {} bytes sent on replay socket {}; commands go to POST /api/replay/{{sessionId}}/command",
                message.getPayloadLength(),
                socket.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable error) {
        log.warn("transport error on replay socket {}: {}", socket.getId(), error.toString());
    }

    /**
     * Writes a frame to the socket.
     *
     * <p>Called from one thread only -- {@link BufferedFrameSink}'s sender -- which is what makes
     * this safe: a {@link WebSocketSession} does not permit concurrent sends.
     */
    private FrameWriter writerFor(WebSocketSession socket) {
        return frame -> {
            byte[] payload = codec.encode(frame);
            if (codec.isText()) {
                socket.sendMessage(new TextMessage(payload));
            } else {
                socket.sendMessage(new BinaryMessage(payload));
            }
        };
    }

    /** Pulls {@code {symbol}} and {@code {date}} out of {@code /ws/replay/AAPL/2012-06-21}. */
    private static SessionRef parseSession(URI uri) {
        String path = uri.getPath();
        String[] segments = path.split("/");
        // ["", "ws", "replay", symbol, date]
        if (segments.length != 5) {
            throw new IllegalArgumentException("expected /ws/replay/{symbol}/{date}, got " + path);
        }
        String symbol = segments[3];
        if (!SYMBOL.matcher(symbol).matches()) {
            throw new IllegalArgumentException("not a usable symbol: " + symbol);
        }
        return new SessionRef(symbol, LocalDate.parse(segments[4]));
    }

    private ReplayOptions parseOptions(URI uri) {
        Map<String, List<String>> query =
                UriComponentsBuilder.fromUri(uri).build().getQueryParams();

        double speed = config.requireSpeedInRange(parseDouble(query, "speed", 1.0));
        int depth = (int) parseLong(query, "depth", config.depth());
        if (depth < 1 || depth > MAX_DEPTH) {
            throw new IllegalArgumentException("depth must be between 1 and " + MAX_DEPTH + ", got: " + depth);
        }
        boolean autoplay = parseBoolean(query, "autoplay");
        return new ReplayOptions(speed, depth, autoplay);
    }

    private static double parseDouble(Map<String, List<String>> query, String key, double fallback) {
        String raw = first(query, key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " is not a number: " + raw);
        }
    }

    private static long parseLong(Map<String, List<String>> query, String key, long fallback) {
        String raw = first(query, key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " is not an integer: " + raw);
        }
    }

    /** Defaults to true, and refuses anything that is not plainly one or the other. */
    private static boolean parseBoolean(Map<String, List<String>> query, String key) {
        String raw = first(query, key);
        if (raw == null || "true".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw)) {
            return false;
        }
        throw new IllegalArgumentException(key + " must be true or false, got: " + raw);
    }

    private static String first(Map<String, List<String>> query, String key) {
        List<String> values = query.get(key);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String reason(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= MAX_CLOSE_REASON_CHARS ? message : message.substring(0, MAX_CLOSE_REASON_CHARS);
    }

    private static void closeQuietly(WebSocketSession socket, CloseStatus status) {
        try {
            if (socket.isOpen()) {
                socket.close(status);
            }
        } catch (IOException e) {
            // The peer is already gone. There is nothing left to tell and nothing to repair;
            // the runner is being torn down by the caller either way.
            log.debug("could not close replay socket {} cleanly: {}", socket.getId(), e.toString());
        }
    }
}
