package dev.tape.engine.config;

import dev.tape.engine.api.ControlRateLimitFilter;
import dev.tape.engine.port.Clock;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * The rate limit, registered ahead of everything else.
 *
 * <p>{@code HIGHEST_PRECEDENCE} deliberately: the point of refusing early is refusing before the
 * request has cost anything, and a limiter sitting behind CORS and dispatch has already paid most
 * of what it was trying to save.
 *
 * <p>Registered as a plain servlet filter rather than through Spring Security. There is no
 * authentication here to integrate with -- see {@code docs/security.md} for why a replay id is the
 * capability -- and pulling in a security filter chain to run one filter would add a dependency
 * whose configuration surface is larger than the thing it configures.
 */
@Configuration
public class ApiSecurityConfig {

    @Bean
    FilterRegistrationBean<ControlRateLimitFilter> controlRateLimit(
            Clock clock,
            MeterRegistry meters,
            @Value("${tape.api.rate-limit.permits-per-second:20}") double permitsPerSecond,
            @Value("${tape.api.rate-limit.burst:40}") double burst,
            @Value("${tape.api.rate-limit.max-tracked-clients:10000}") int maxTrackedClients) {

        FilterRegistrationBean<ControlRateLimitFilter> registration = new FilterRegistrationBean<>(
                new ControlRateLimitFilter(clock, permitsPerSecond, burst, maxTrackedClients, meters));
        registration.addUrlPatterns("/api/replay/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
