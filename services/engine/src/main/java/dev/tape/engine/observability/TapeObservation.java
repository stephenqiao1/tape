package dev.tape.engine.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.function.Supplier;

/**
 * The four things this system does, named once.
 *
 * <p>Each constant is simultaneously a span name and a timer name: Micrometer's
 * {@link Observation} emits both from one instrumentation point, so a trace and a latency
 * histogram can never describe different code. Two separate instrumentations of the same call --
 * a span here, a {@code Timer} there -- drift the first time somebody moves one of them.
 *
 * <p>Names are dotted and stable. They are a monitoring contract: a dashboard, an alert rule and a
 * trace query all key on them, so renaming one is a breaking change in the same way renaming a
 * column is.
 *
 * <h2>Where instrumentation is allowed to live</h2>
 *
 * <p>Nowhere near {@code book}, {@code replay}, {@code surveillance} or {@code narrative}. Those
 * packages are pure by contract ({@code AGENTS.md} §1) and an {@link ObservationRegistry} is a
 * live handle to an exporter, a clock and a thread-local context -- three of the things purity
 * exists to keep out. Every span in this repository is opened at an edge: a CLI runner, a service
 * that already reaches a database, or the HTTP adapter that already opens a socket.
 *
 * <p>{@link ObservationRegistry#NOOP} is the value tests pass. It is not a stub: Micrometer's
 * documented no-op registry short-circuits the whole path, so an instrumented class under test
 * behaves exactly as an uninstrumented one and no test has to know observability exists.
 */
public final class TapeObservation {

    /** Reading a session out of vendor files and into storage, snapshots included. */
    public static final String INGEST = "tape.ingest";

    /** The message rows of an ingest. Child of {@link #INGEST}. */
    public static final String INGEST_MESSAGES = "tape.ingest.messages";

    /** The book snapshots of an ingest. Child of {@link #INGEST}. */
    public static final String INGEST_SNAPSHOTS = "tape.ingest.snapshots";

    /** Reconstructing the book at a timestamp: snapshot lookup plus forward replay. */
    public static final String SEEK = "tape.seek";

    /** A batch surveillance scan over a whole session. */
    public static final String DETECT = "tape.detect";

    /** Explaining a session's alerts. */
    public static final String NARRATE = "tape.narrate";

    /** One call to a language-model vendor. Child of {@link #NARRATE}. */
    public static final String NARRATE_PROVIDER = "tape.narrate.provider";

    /**
     * Tag keys.
     *
     * <p>All low cardinality, deliberately. A symbol is one of a few hundred; a session date is
     * one of a few hundred. What is <em>not</em> here is a session id, an order id or a timestamp
     * -- each of those would mint a new time series per request and turn a metrics backend into an
     * outage.
     */
    public static final String SYMBOL = "symbol";

    public static final String PROVIDER = "provider";

    public static final String MODEL = "model";

    private TapeObservation() {}

    /** Runs {@code work} inside a named observation, returning its value. */
    public static <T> T observe(ObservationRegistry registry, String name, String symbol, Supplier<T> work) {
        return Observation.createNotStarted(name, registry)
                .lowCardinalityKeyValue(SYMBOL, symbol)
                .observe(work);
    }

    /** Runs {@code work} inside a named observation. */
    public static void observe(ObservationRegistry registry, String name, String symbol, Runnable work) {
        Observation.createNotStarted(name, registry)
                .lowCardinalityKeyValue(SYMBOL, symbol)
                .observe(work);
    }
}
