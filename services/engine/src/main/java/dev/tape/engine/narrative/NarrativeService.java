package dev.tape.engine.narrative;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Alert in, text out. The whole narrative layer, in one method.
 *
 * <p>{@link #describe} takes a {@link NarrativeRequest} -- a finished alert, its evidence, and a
 * photograph of the book -- and returns a {@link Narrative}. It has no store, no message stream, no
 * detector and no sink. There is no method here that returns an alert, and no argument here that
 * could receive one back, so this service cannot create, suppress or modify a finding no matter
 * what a model sends it. See this package's javadoc for the three ways that is enforced.
 *
 * <p>What it does do, in order:
 *
 * <ol>
 *   <li>route, via {@link ModelRouter};
 *   <li>build the prompt and hash it;
 *   <li>serve from {@link NarrativeCache} if that hash has been explained before;
 *   <li>call the provider named by the routed model;
 *   <li>record what it cost.
 * </ol>
 *
 * <p>Every failure below step three degrades rather than throws. No provider configured, generation
 * switched off, a vendor unreachable, rate limited, or declining -- all of these produce a
 * narrative whose status is {@link NarrativeStatus#UNAVAILABLE} and whose detail says which. The
 * alert itself, its severity, its span and its full structured evidence are unaffected, because
 * they were computed before this package was involved and do not depend on it. That is the point
 * of the split: the product is fully functional without the model.
 *
 * <p>Thread-safe, given thread-safe {@link LanguageModel}s.
 */
public final class NarrativeService {

    private final NarrativeConfig config;
    private final ModelRouter router;
    private final PromptBuilder prompts;
    private final NarrativeCache cache;
    private final Map<String, LanguageModel> providers;

    /**
     * @param providers the vendors available, keyed by {@link LanguageModel#provider()}. May be
     *     empty -- that is the no-credentials case, and it is a supported way to run.
     */
    public NarrativeService(NarrativeConfig config, Iterable<LanguageModel> providers) {
        this.config = Objects.requireNonNull(config, "config");
        this.router = new ModelRouter(config);
        this.prompts = new PromptBuilder(config);
        this.cache = new NarrativeCache(config);
        Map<String, LanguageModel> byName = new LinkedHashMap<>();
        for (LanguageModel provider : providers) {
            LanguageModel previous = byName.put(provider.provider(), provider);
            if (previous != null) {
                // Two clients for one provider name means one of them silently never runs, and
                // which one is decided by bean ordering. That is a wiring bug, not a fallback.
                throw new IllegalArgumentException("two language models both claim provider " + provider.provider());
            }
        }
        this.providers = Map.copyOf(byName);
    }

    /** Explains one alert. Never throws for a reason a reviewer would care about. */
    public Narrative describe(NarrativeRequest request) {
        Objects.requireNonNull(request, "request");

        RoutingDecision decision = router.route(request.complexity());
        CompletionRequest completion = new CompletionRequest(decision.model(), prompts.system(), prompts.user(request));
        String hash = EvidenceDigest.of(completion);

        Optional<Narrative> cached = cache.get(hash);
        if (cached.isPresent()) {
            return cached.get().asCacheHit();
        }

        if (!config.enabled()) {
            return Narrative.unavailable(hash, decision, "narrative generation is disabled in configuration");
        }
        LanguageModel provider = providers.get(decision.model().provider());
        if (provider == null) {
            return Narrative.unavailable(
                    hash,
                    decision,
                    "no client is configured for provider '" + decision.model().provider()
                            + "'; set its credentials to enable narratives");
        }

        Completion answer;
        try {
            answer = provider.complete(completion);
        } catch (LanguageModelException e) {
            // The one place this exception is caught. A missing sentence must not cost a reviewer
            // the alert -- see LanguageModelException's javadoc for why this differs from a failed
            // book write, which is never absorbed.
            return Narrative.unavailable(hash, decision, e.getMessage());
        }

        NarrativeCost cost = new NarrativeCost(
                decision.model().provider(),
                decision.model().modelId(),
                decision.tier(),
                answer.inputTokens(),
                answer.outputTokens(),
                answer.latencyMillis(),
                decision.model().costMicros(answer.inputTokens(), answer.outputTokens()),
                true);
        Narrative narrative = Narrative.generated(answer.text().strip(), hash, cost);
        cache.put(narrative);
        return narrative;
    }

    /**
     * Seeds the cache with narratives that were generated before this process started.
     *
     * <p>Without this the cache would only dedupe <em>within</em> a run, and "never pay twice for
     * the same alert" would quietly mean "never pay twice in the same JVM" -- so re-running a
     * narration after a re-scan would buy every unchanged narrative again. The digest is what makes
     * it safe: it covers the evidence, the book, the model and the system prompt, so an alert whose
     * evidence moved because a threshold changed gets a fresh narrative and only an alert that is
     * genuinely identical is reused.
     *
     * <p>Only {@link NarrativeStatus#GENERATED} entries are taken. A stored {@code CACHED} row is
     * already a reuse of one of them, and a stored {@code UNAVAILABLE} is a failure that must not
     * outlive the vendor that caused it.
     */
    public void warmCache(Iterable<Narrative> previous) {
        for (Narrative narrative : previous) {
            cache.put(narrative);
        }
    }

    /** Which providers this service can actually reach. Empty means every narrative degrades. */
    public Set<String> configuredProviders() {
        return providers.keySet();
    }

    /** The cache, for a runner that wants to report its hit rate. */
    public NarrativeCache cache() {
        return cache;
    }
}
