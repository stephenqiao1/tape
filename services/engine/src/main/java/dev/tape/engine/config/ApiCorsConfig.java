package dev.tape.engine.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Lets the viewer reach the control endpoint.
 *
 * The viewer is served from a different origin than the engine — Vite on 5173, the engine on
 * 8080 — so every {@code POST /api/replay/{id}/command} is a cross-origin request with a JSON
 * content type, which means a preflight. Without this, the browser refuses the request before it
 * is sent and <em>every</em> transport control silently does nothing: play, pause, seek, speed.
 *
 * <p>The WebSocket is unaffected and always was. A WebSocket handshake is not subject to CORS;
 * it carries an {@code Origin} header that the server checks itself, which is what
 * {@link ReplayWebSocketConfig} does. That asymmetry is why frames could stream perfectly while
 * no command ever arrived.
 *
 * <p>Same allow-list as the socket, deliberately: one property to widen, and no way to end up
 * with a client that can watch a replay but not drive it, or the reverse.
 */
@Configuration
public class ApiCorsConfig implements WebMvcConfigurer {

    private final String[] allowedOrigins;

    public ApiCorsConfig(@Value("${tape.replay.allowed-origins:http://localhost:5173}") String[] allowedOrigins) {
        this.allowedOrigins = allowedOrigins.clone();
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins)
                .allowedMethods("GET", "POST")
                .allowedHeaders("Content-Type");
    }
}
