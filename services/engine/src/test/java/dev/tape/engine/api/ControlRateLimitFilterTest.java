package dev.tape.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.port.Clock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The ceiling on the control endpoints.
 *
 * <p>Against a clock the test moves by hand, per {@code AGENTS.md} §2 -- a rate limiter tested by
 * sleeping is a test that is slow when it passes and flaky when the machine is busy.
 */
class ControlRateLimitFilterTest {

    private static final long SECOND_NANOS = 1_000_000_000L;

    /** Counts how many requests reached the thing behind the filter. */
    private static final class CountingChain implements FilterChain {

        private int passed;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            passed++;
        }
    }

    /** A clock the test advances. The one impure thing the filter touches. */
    private static final class SteppableClock implements Clock {

        private long nanos;

        @Override
        public long nanoTime() {
            return nanos;
        }

        void advance(long by) {
            nanos += by;
        }
    }

    private final SteppableClock clock = new SteppableClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private ControlRateLimitFilter filter(double permitsPerSecond, double burst, int maxTrackedClients) {
        return new ControlRateLimitFilter(clock, permitsPerSecond, burst, maxTrackedClients, meters);
    }

    private static MockHttpServletRequest command(String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/replay/abc/command");
        request.setRemoteAddr(remoteAddress);
        return request;
    }

    private int rejectedCount() {
        return (int) meters.counter("tape.api.rate_limited").count();
    }

    // --- the allowance ----------------------------------------------------------------

    @Test
    void letsABurstThroughAndThenRefuses() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 3, 100);
        CountingChain chain = new CountingChain();

        for (int i = 0; i < 3; i++) {
            filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        }
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.1"), refused, chain);

        assertThat(chain.passed).as("the burst allowance, and not one more").isEqualTo(3);
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
        assertThat(rejectedCount()).isEqualTo(1);
    }

    @Test
    void refillsOverTime() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 2, 100);
        CountingChain chain = new CountingChain();

        filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.1"), refused, chain);
        assertThat(refused.getStatus()).isEqualTo(429);

        // 10 per second, so a tenth of a second buys exactly one.
        clock.advance(SECOND_NANOS / 10);
        MockHttpServletResponse allowed = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.1"), allowed, chain);

        assertThat(allowed.getStatus()).isEqualTo(200);
        assertThat(chain.passed).isEqualTo(3);
    }

    @Test
    void doesNotRefillPastTheBurstCeiling() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 2, 100);
        CountingChain chain = new CountingChain();

        // An hour of idling must not buy an hour of requests.
        clock.advance(3_600 * SECOND_NANOS);
        for (int i = 0; i < 5; i++) {
            filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        }

        assertThat(chain.passed).isEqualTo(2);
    }

    /** One noisy client must not spend another client's allowance. */
    @Test
    void chargesEachCallerSeparately() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 1, 100);
        CountingChain chain = new CountingChain();

        filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        MockHttpServletResponse noisyAgain = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.1"), noisyAgain, chain);
        MockHttpServletResponse other = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.2"), other, chain);

        assertThat(noisyAgain.getStatus()).isEqualTo(429);
        assertThat(other.getStatus()).isEqualTo(200);
    }

    /**
     * A forwarded header is caller-controlled, so honouring it would be an opt-out from the limit.
     */
    @Test
    void ignoresAForwardedForHeader() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 1, 100);
        CountingChain chain = new CountingChain();

        MockHttpServletRequest first = command("10.0.0.1");
        first.addHeader("X-Forwarded-For", "1.2.3.4");
        filter.doFilter(first, new MockHttpServletResponse(), chain);

        MockHttpServletRequest second = command("10.0.0.1");
        second.addHeader("X-Forwarded-For", "5.6.7.8");
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(second, refused, chain);

        assertThat(refused.getStatus())
                .as("a different X-Forwarded-For must not buy a fresh bucket")
                .isEqualTo(429);
    }

    // --- what it does not limit --------------------------------------------------------

    @Test
    void leavesEverythingOutsideTheControlSurfaceAlone() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(10, 1, 100);
        CountingChain chain = new CountingChain();

        MockHttpServletRequest alerts = new MockHttpServletRequest("GET", "/api/alerts/AAPL/2012-06-21");
        alerts.setRemoteAddr("10.0.0.1");
        for (int i = 0; i < 50; i++) {
            filter.doFilter(alerts, new MockHttpServletResponse(), chain);
        }

        assertThat(chain.passed).isEqualTo(50);
        assertThat(rejectedCount()).isZero();
    }

    // --- bounds -------------------------------------------------------------------------

    /**
     * The map is capped, and reaching the cap lets requests through rather than growing.
     *
     * <p>Deliberate, and the opposite of what a limiter usually does at its limit: a rate limiter
     * that the traffic it is limiting can turn into a memory leak has made the problem worse.
     */
    @Test
    void stopsTrackingRatherThanGrowingPastItsBound() throws ServletException, IOException {
        ControlRateLimitFilter filter = filter(1, 1, 2);
        CountingChain chain = new CountingChain();

        filter.doFilter(command("10.0.0.1"), new MockHttpServletResponse(), chain);
        filter.doFilter(command("10.0.0.2"), new MockHttpServletResponse(), chain);
        // Third address: no bucket left to mint, so it passes rather than being tracked.
        MockHttpServletResponse third = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.3"), third, chain);
        MockHttpServletResponse thirdAgain = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.3"), thirdAgain, chain);

        assertThat(third.getStatus()).isEqualTo(200);
        assertThat(thirdAgain.getStatus()).isEqualTo(200);
        // The two tracked addresses are still limited.
        MockHttpServletResponse trackedAgain = new MockHttpServletResponse();
        filter.doFilter(command("10.0.0.1"), trackedAgain, chain);
        assertThat(trackedAgain.getStatus()).isEqualTo(429);
    }

    @Test
    void refusesConfigurationThatWouldDisableItself() {
        assertThatThrownBy(() -> filter(0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> filter(1, 0, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one request");
        assertThatThrownBy(() -> filter(1, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
