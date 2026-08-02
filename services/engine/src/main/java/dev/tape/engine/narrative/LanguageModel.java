package dev.tape.engine.narrative;

/**
 * One vendor that can answer a prompt.
 *
 * <p>Declared here rather than in {@code dev.tape.engine.port} because this package must not
 * depend on anything outward -- the same reason {@code surveillance.AlertSink} lives beside its
 * detectors. Implementations are in {@code dev.tape.engine.adapter}, where HTTP, API keys and a
 * clock belong.
 *
 * <p>Deliberately small. Everything vendor-shaped -- endpoint, auth scheme, JSON field names,
 * whether the model accepts an effort hint -- is behind {@link #complete}, and nothing above this
 * interface knows which vendor answered except by reading {@link #provider()}. That is what lets
 * {@link ModelRouter} route across providers by changing a string in a config file.
 *
 * <p>Implementations must be thread-safe.
 */
public interface LanguageModel {

    /**
     * The provider name this implementation answers to, matched against
     * {@link ModelSpec#provider()}. Lower-case and stable: it is written into
     * {@code market.alerts} and read back by the cost dashboard.
     */
    String provider();

    /**
     * Sends the prompt and returns what came back.
     *
     * <p>The implementation measures its own latency, because the round trip is the thing being
     * measured and the caller cannot see where it starts and ends. It does not retry: a narrative
     * is optional, a failed one degrades to "unavailable" with a reason, and re-running the
     * narrate command is a cheaper and more visible retry than one buried in an adapter.
     *
     * @throws LanguageModelException on any failure to obtain usable text -- transport, auth, rate
     *     limit, a refusal, an unparseable body, or an empty reply. Never returns a
     *     {@link Completion} whose text is blank; a blank narrative attached to an alert reads as
     *     "the model had nothing to say about this", which is a claim the vendor did not make.
     */
    Completion complete(CompletionRequest request);
}
