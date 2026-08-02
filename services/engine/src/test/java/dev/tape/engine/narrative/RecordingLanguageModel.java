package dev.tape.engine.narrative;

import java.util.ArrayList;
import java.util.List;

/**
 * A provider that answers from a script and remembers what it was asked.
 *
 * <p>Hand-written rather than a mocking framework. The interface has one method, the fake is
 * twenty lines, and what the tests need from it -- how many times it was called, and with what --
 * is a field rather than a verification DSL. It also means the assertions are about behaviour
 * ("one call, not two") rather than about a mock having been invoked, which {@code AGENTS.md} §5
 * calls out as a test that tests nothing.
 */
final class RecordingLanguageModel implements LanguageModel {

    private final String provider;
    private final List<CompletionRequest> calls = new ArrayList<>();
    private final long inputTokens;
    private final long outputTokens;
    private final long latencyMillis;
    private RuntimeException failure;

    RecordingLanguageModel(String provider) {
        this(provider, 1_000L, 100L, 250L);
    }

    RecordingLanguageModel(String provider, long inputTokens, long outputTokens, long latencyMillis) {
        this.provider = provider;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.latencyMillis = latencyMillis;
    }

    /** Makes every subsequent call fail, as an unreachable or refusing vendor would. */
    RecordingLanguageModel failingWith(RuntimeException failure) {
        this.failure = failure;
        return this;
    }

    @Override
    public String provider() {
        return provider;
    }

    @Override
    public Completion complete(CompletionRequest request) {
        calls.add(request);
        if (failure != null) {
            throw failure;
        }
        return new Completion(
                "Four bids totalling 401 shares were placed, then three were cancelled.",
                inputTokens,
                outputTokens,
                latencyMillis);
    }

    List<CompletionRequest> calls() {
        return List.copyOf(calls);
    }

    int callCount() {
        return calls.size();
    }
}
