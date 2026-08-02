package dev.tape.engine.api;

import dev.tape.engine.port.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A per-caller ceiling on the REST control endpoints.
 *
 * <h2>What this is for, and what it is not</h2>
 *
 * <p>{@code POST /api/replay/{id}/command} is unauthenticated by design -- a replay is addressed by
 * an unguessable id handed out over its own socket -- so the only thing standing between it and a
 * loop is arithmetic. The replay's own command queue already refuses a client sending faster than
 * it ticks, but it refuses <em>after</em> the request has been parsed, dispatched and matched
 * against a session. This refuses before any of that.
 *
 * <p>It is <b>not</b> a defence against a distributed attacker: the key is a remote address, and an
 * address is trivially varied. It is a defence against the realistic failure -- a runaway client, a
 * scrubber wired to fire on every mouse move, a test loop left running -- and against one caller
 * being able to occupy every request thread in the pool. Anything stronger belongs at an ingress
 * that can see more than this process can.
 *
 * <h2>Token bucket</h2>
 *
 * <p>A bucket per remote address, refilled continuously at {@code permitsPerSecond} and capped at
 * {@code burst}. A burst allowance is what makes this usable: dragging a scrub bar legitimately
 * emits a dozen seeks in a second, and a flat per-second limit would reject the honest case while
 * barely inconveniencing the loop.
 *
 * <h2>Bounds</h2>
 *
 * <p>The bucket map is the one accumulating structure here, and it is capped
 * ({@code AGENTS.md} §5). Past {@code maxTrackedClients} the filter stops minting buckets and lets
 * requests through rather than growing: a rate limiter that can be turned into a memory leak by the
 * traffic it is limiting has made the problem worse. That ceiling is far above any real client
 * count, so reaching it means something is spoofing addresses -- which this could not have stopped
 * anyway.
 *
 * <p>Time comes from {@link Clock}, so the limiter is testable without sleeping.
 */
public final class ControlRateLimitFilter extends OncePerRequestFilter {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    /** Only the control surface. Read-only endpoints are cheap and are not worth rejecting. */
    private static final String CONTROL_PREFIX = "/api/replay/";

    private final Clock clock;
    private final double permitsPerSecond;
    private final double burst;
    private final int maxTrackedClients;
    private final Counter rejected;

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public ControlRateLimitFilter(
            Clock clock, double permitsPerSecond, double burst, int maxTrackedClients, MeterRegistry registry) {
        if (permitsPerSecond <= 0) {
            throw new IllegalArgumentException("permitsPerSecond must be positive, got: " + permitsPerSecond);
        }
        if (burst < 1) {
            throw new IllegalArgumentException("burst must allow at least one request, got: " + burst);
        }
        if (maxTrackedClients < 1) {
            throw new IllegalArgumentException("maxTrackedClients must be positive, got: " + maxTrackedClients);
        }
        this.clock = clock;
        this.permitsPerSecond = permitsPerSecond;
        this.burst = burst;
        this.maxTrackedClients = maxTrackedClients;
        this.rejected = Counter.builder("tape.api.rate_limited")
                .description("Control requests refused by the per-caller rate limit.")
                .baseUnit("requests")
                .register(registry);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(CONTROL_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (allow(key(request))) {
            chain.doFilter(request, response);
            return;
        }
        rejected.increment();
        // 429 with Retry-After, so a well-behaved client backs off rather than tightening its loop.
        // The body is deliberately not JSON-shaped as an error object: nothing parses it, and the
        // less this endpoint says to an unauthenticated caller the better.
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", "1");
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("rate limit exceeded");
    }

    /**
     * Who to charge.
     *
     * <p>The socket's peer address, never a forwarded header. {@code X-Forwarded-For} is
     * caller-controlled unless a trusted proxy is known to rewrite it, and honouring it here would
     * hand every client a way to opt out of the limit by setting one.
     */
    private static String key(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        return address == null ? "unknown" : address;
    }

    private boolean allow(String key) {
        Bucket bucket = buckets.get(key);
        if (bucket == null) {
            if (buckets.size() >= maxTrackedClients) {
                return true;
            }
            bucket = buckets.computeIfAbsent(key, ignored -> new Bucket(clock.nanoTime(), burst));
        }
        return bucket.take(clock.nanoTime(), permitsPerSecond, burst);
    }

    /**
     * One caller's allowance.
     *
     * <p>Both fields move together on every take, so they are guarded by the object's own monitor
     * rather than held as two independent atomics -- two atomics would let a refill interleave with
     * a take and hand out a permit twice. The lock is per caller and held for a few arithmetic
     * operations.
     */
    private static final class Bucket {

        private long lastRefillNanos;
        private double permits;

        Bucket(long nowNanos, double initialPermits) {
            this.lastRefillNanos = nowNanos;
            this.permits = initialPermits;
        }

        synchronized boolean take(long nowNanos, double permitsPerSecond, double capacity) {
            long elapsed = nowNanos - lastRefillNanos;
            if (elapsed > 0) {
                permits = Math.min(capacity, permits + (double) elapsed / NANOS_PER_SECOND * permitsPerSecond);
                lastRefillNanos = nowNanos;
            }
            if (permits < 1.0) {
                return false;
            }
            permits -= 1.0;
            return true;
        }
    }
}
