package dev.tape.engine.config;

import dev.tape.engine.api.ReplayWebSocketHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Publishes {@code /ws/replay/{symbol}/{date}}.
 *
 * <p>Raw WebSocket, not STOMP. There is one publisher and one subscriber per connection and no
 * routing to do; a message broker on top of that would be a dependency and a protocol layer bought
 * for nothing.
 *
 * <p>The pattern is registered as {@code /ws/replay/*}{@code /*} -- Ant matching, where each
 * {@code *} is one path segment -- and the handler pulls the symbol and date out of the URI itself.
 *
 * <p>Origins are an allow-list, not {@code *}. The default lets the Vite dev server on :5173
 * connect and nothing else; {@code websocat} and other non-browser clients send no {@code Origin}
 * header and are unaffected either way. Widening this is a deliberate act, not a default.
 */
@Configuration
@EnableWebSocket
public class ReplayWebSocketConfig implements WebSocketConfigurer {

    private final ReplayWebSocketHandler handler;
    private final String[] allowedOrigins;

    public ReplayWebSocketConfig(
            ReplayWebSocketHandler handler,
            @Value("${tape.replay.allowed-origins:http://localhost:5173}") String[] allowedOrigins) {
        this.handler = handler;
        this.allowedOrigins = allowedOrigins.clone();
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/replay/*/*").setAllowedOriginPatterns(allowedOrigins);
    }
}
