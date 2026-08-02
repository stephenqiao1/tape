package dev.tape.engine.transport;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.Clock;
import dev.tape.engine.port.ReplaySource;
import dev.tape.engine.port.ReplaySourceFactory;
import dev.tape.engine.replay.ReplayCommand;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.replay.ReplaySession;
import dev.tape.engine.surveillance.SurveillanceConfig;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every replay running in this process, addressable by id.
 *
 * <p>The id is what makes {@code POST /api/replay/{sessionId}/command} possible: a WebSocket
 * connection is not addressable from an HTTP request, so a replay is given a name on connect, the
 * name goes out in the first {@link dev.tape.engine.replay.StateFrame}, and control arrives later
 * by that name.
 *
 * <h2>Bounds</h2>
 *
 * <p>The map is bounded by {@code maxReplays} and the bound is enforced with a compare-and-set
 * before anything is allocated, not with a size check after. A replay removes itself when its
 * connection ends, whether that end was clean, a client disappearing, or a failure.
 *
 * <p>One scheduler is shared by every replay. Ticks are short by construction -- the engine bounds
 * per-tick work -- so a small pool serves many replays; when it cannot, replays report {@code
 * lagging} rather than silently drifting.
 */
public final class ReplayRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ReplayRegistry.class);

    private static final long SHUTDOWN_GRACE_SECONDS = 5L;

    private final Map<String, ReplayRunner> runners = new ConcurrentHashMap<>();
    private final AtomicInteger active = new AtomicInteger();

    private final ScheduledExecutorService scheduler;
    private final ReplaySourceFactory sources;
    private final Clock clock;
    private final ReplayConfig config;
    private final SurveillanceConfig surveillance;
    private final Supplier<String> idGenerator;
    private final int maxReplays;
    private final ReplayMeters meters;

    /**
     * @param idGenerator mints session ids. Injected rather than called inline so the engine stays
     *     free of randomness and a test can name its replays predictably.
     */
    public ReplayRegistry(
            ReplaySourceFactory sources,
            Clock clock,
            ReplayConfig config,
            SurveillanceConfig surveillance,
            Supplier<String> idGenerator,
            int maxReplays,
            int tickThreads) {
        this(sources, clock, config, surveillance, idGenerator, maxReplays, tickThreads, ReplayMeters.NONE);
    }

    /** As above, counting what its replays deliver. */
    public ReplayRegistry(
            ReplaySourceFactory sources,
            Clock clock,
            ReplayConfig config,
            SurveillanceConfig surveillance,
            Supplier<String> idGenerator,
            int maxReplays,
            int tickThreads,
            ReplayMeters meters) {
        if (maxReplays < 1) {
            throw new IllegalArgumentException("maxReplays must be positive, got: " + maxReplays);
        }
        if (tickThreads < 1) {
            throw new IllegalArgumentException("tickThreads must be positive, got: " + tickThreads);
        }
        this.sources = sources;
        this.clock = clock;
        this.config = config;
        this.surveillance = surveillance;
        this.idGenerator = idGenerator;
        this.maxReplays = maxReplays;
        this.meters = meters;
        this.scheduler = Executors.newScheduledThreadPool(tickThreads, runnable -> {
            Thread thread = new Thread(runnable, "replay-tick");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Opens a replay over an ingested session and starts it.
     *
     * @param sink where its frames go. Already started by the caller, which owns the transport.
     * @param onTerminated called once, with a reason, when the replay ends for any cause.
     * @throws ReplayCapacityException if the process is already running {@code maxReplays}.
     * @throws java.util.NoSuchElementException if the session was never ingested.
     */
    public ReplayRunner open(SessionRef session, ReplayOptions options, FrameSink sink, Consumer<String> onTerminated) {
        reserve();

        String id = idGenerator.get();
        ReplaySource source;
        try {
            source = sources.open(session);
        } catch (RuntimeException e) {
            active.decrementAndGet();
            throw e;
        }

        ReplaySession engine = new ReplaySession(
                id, session, source, clock, config.withDepth(options.depth()), surveillance, options.speed());
        ReplayRunner runner = new ReplayRunner(
                engine,
                sink,
                config.tickIntervalNanos(),
                reason -> {
                    if (runners.remove(id) != null) {
                        active.decrementAndGet();
                    }
                    onTerminated.accept(reason);
                },
                meters);
        runners.put(id, runner);

        try {
            runner.start(scheduler);
        } catch (RuntimeException e) {
            // start() failed before anything was scheduled; terminate to run the removal callback
            // rather than leaking the reservation and the source.
            runner.terminate("could not start: " + e.getMessage());
            throw e;
        }
        if (options.autoplay()) {
            runner.submit(new ReplayCommand.Play());
        }
        log.info(
                "replay {} opened for {} at {}x depth {} ({} of {} in use)",
                id,
                session,
                options.speed(),
                options.depth(),
                active.get(),
                maxReplays);
        return runner;
    }

    /** The replay with that id, if it is still running. */
    public Optional<ReplayRunner> find(String sessionId) {
        return Optional.ofNullable(runners.get(sessionId));
    }

    /** How many replays are running. */
    public int activeReplays() {
        return active.get();
    }

    /** Claims a slot, or refuses. Compare-and-set so two connections cannot both see the last one. */
    private void reserve() {
        while (true) {
            int current = active.get();
            if (current >= maxReplays) {
                throw new ReplayCapacityException(
                        "already running " + current + " replays, the configured maximum. Close one first.");
            }
            if (active.compareAndSet(current, current + 1)) {
                return;
            }
        }
    }

    @Override
    public void close() {
        // Copy first: terminating a runner removes it from the map.
        for (ReplayRunner runner : List.copyOf(runners.values())) {
            runner.terminate("engine shutting down");
        }
        shutdown(scheduler);
    }

    private static void shutdown(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
