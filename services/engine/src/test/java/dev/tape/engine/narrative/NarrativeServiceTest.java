package dev.tape.engine.narrative;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.surveillance.Alert;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The seam: alert in, text out, and nothing else on the way through.
 *
 * <p>Covers the four things the design claims -- routing reaches the right vendor, the cache
 * prevents a second call, every failure degrades instead of throwing, and the cost recorded is the
 * cost the routed model's prices imply.
 */
class NarrativeServiceTest {

    private static final LocalDate DATE = LocalDate.of(2012, 6, 21);

    private static final BookSnapshot BOOK = new BookSnapshot(
            List.of(new BookLevel(5_857_900L, 400L), new BookLevel(5_857_600L, 300L)),
            List.of(new BookLevel(5_858_200L, 500L)));

    private static NarrativeRequest request(Alert alert, AlertComplexity complexity) {
        return new NarrativeRequest("AAPL", DATE, alert, BOOK, complexity);
    }

    private static NarrativeRequest simple(Alert alert) {
        return request(alert, new AlertComplexity(4, 300_000_000L, 1));
    }

    private static NarrativeRequest complex(Alert alert) {
        return request(alert, new AlertComplexity(4, 300_000_000L, 3));
    }

    // --- the happy path -------------------------------------------------------------

    @Test
    void generatesFromTheRoutedProviderAndCostsItAtThatModelsPrices() {
        RecordingLanguageModel anthropic = new RecordingLanguageModel("anthropic", 1_000L, 100L, 250L);
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(anthropic));

        Narrative narrative = service.describe(simple(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L)));

        assertThat(narrative.status()).isEqualTo(NarrativeStatus.GENERATED);
        assertThat(narrative.text()).isNotBlank();
        assertThat(narrative.cost().modelId()).isEqualTo("claude-haiku-4-5");
        assertThat(narrative.cost().tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(narrative.cost().billed()).isTrue();
        assertThat(narrative.cost().latencyMillis()).isEqualTo(250L);
        // Haiku 4.5 at $1.00 in / $5.00 out per MTok: 1000 * 1 + 100 * 5 = 1500 micros.
        assertThat(narrative.cost().costMicros()).isEqualTo(1_500L);
    }

    /**
     * Two vendors behind one interface, and the router picking between them.
     *
     * <p>This is the "demonstrably spans providers" claim, stated as behaviour: the simple tier's
     * call lands on the OpenAI client and the complex tier's on the Anthropic one, with nothing
     * above {@link LanguageModel} aware that they are different companies.
     */
    @Test
    void dispatchesEachTierToItsOwnVendor() {
        RecordingLanguageModel openAi = new RecordingLanguageModel("openai");
        RecordingLanguageModel anthropic = new RecordingLanguageModel("anthropic");
        NarrativeConfig split = configWith(
                new ModelSpec("openai", "a-small-model", 150_000L, 600_000L, 400, ""),
                new ModelSpec("anthropic", "claude-opus-5", 5_000_000L, 25_000_000L, 2_000, "low"));
        NarrativeService service = new NarrativeService(split, List.of(openAi, anthropic));

        Narrative cheap = service.describe(simple(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 1L)));
        Narrative expensive = service.describe(complex(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L)));

        assertThat(openAi.callCount()).isEqualTo(1);
        assertThat(anthropic.callCount()).isEqualTo(1);
        assertThat(cheap.cost().provider()).isEqualTo("openai");
        assertThat(expensive.cost().provider()).isEqualTo("anthropic");
    }

    // --- the cache ------------------------------------------------------------------

    @Test
    void neverPaysTwiceForTheSameEvidence() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);

        Narrative first = service.describe(simple(alert));
        Narrative second = service.describe(simple(alert));

        assertThat(provider.callCount())
                .as("the second lookup must not reach the vendor")
                .isEqualTo(1);
        assertThat(first.status()).isEqualTo(NarrativeStatus.GENERATED);
        assertThat(second.status()).isEqualTo(NarrativeStatus.CACHED);
        assertThat(second.text()).isEqualTo(first.text());
        assertThat(second.evidenceHash()).isEqualTo(first.evidenceHash());
        // The reuse carries the original's price so the saving can be counted, but is not billed.
        assertThat(second.cost().billed()).isFalse();
        assertThat(second.cost().costMicros()).isEqualTo(first.cost().costMicros());
        assertThat(second.cost().latencyMillis()).isZero();
    }

    /**
     * A narration run that follows an earlier one pays nothing for the alerts that did not change.
     *
     * <p>Without this the cache would only dedupe within a process, and "never pay twice for the
     * same alert" would mean "never pay twice in the same JVM" -- which is not the promise.
     */
    @Test
    void reusesNarrativesGeneratedBeforeThisProcessStarted() {
        RecordingLanguageModel firstRun = new RecordingLanguageModel("anthropic");
        NarrativeService before = new NarrativeService(NarrativeConfig.defaults(), List.of(firstRun));
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);
        Narrative stored = before.describe(simple(alert));

        RecordingLanguageModel secondRun = new RecordingLanguageModel("anthropic");
        NarrativeService after = new NarrativeService(NarrativeConfig.defaults(), List.of(secondRun));
        after.warmCache(List.of(stored));
        Narrative reused = after.describe(simple(alert));

        assertThat(secondRun.callCount()).isZero();
        assertThat(reused.status()).isEqualTo(NarrativeStatus.CACHED);
        assertThat(reused.text()).isEqualTo(stored.text());
    }

    /** Evidence that moved -- a threshold changed, a rescan -- must not reuse the old sentence. */
    @Test
    void doesNotReuseAWarmedNarrativeWhoseEvidenceChanged() {
        RecordingLanguageModel firstRun = new RecordingLanguageModel("anthropic");
        NarrativeService before = new NarrativeService(NarrativeConfig.defaults(), List.of(firstRun));
        Narrative stored = before.describe(simple(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L)));

        RecordingLanguageModel secondRun = new RecordingLanguageModel("anthropic");
        NarrativeService after = new NarrativeService(NarrativeConfig.defaults(), List.of(secondRun));
        after.warmCache(List.of(stored));
        Narrative fresh = after.describe(simple(TestAlerts.layering(5, TestAlerts.OPEN_NANOS, 300_000_000L)));

        assertThat(secondRun.callCount()).isEqualTo(1);
        assertThat(fresh.status()).isEqualTo(NarrativeStatus.GENERATED);
    }

    /** A failure recorded last time must not outlive the vendor that caused it. */
    @Test
    void doesNotWarmTheCacheWithAnUnavailableNarrative() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);

        service.warmCache(List.of(Narrative.unavailable(
                "any-digest",
                new RoutingDecision(
                        ModelTier.SIMPLE, NarrativeConfig.defaults().models().simple(), "one detector"),
                "rate limited")));

        assertThat(service.describe(simple(alert)).status()).isEqualTo(NarrativeStatus.GENERATED);
        assertThat(provider.callCount()).isEqualTo(1);
    }

    @Test
    void treatsDifferentEvidenceAsADifferentNarrative() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));

        service.describe(simple(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L)));
        service.describe(simple(TestAlerts.layering(5, TestAlerts.OPEN_NANOS, 300_000_000L)));

        assertThat(provider.callCount()).isEqualTo(2);
    }

    /**
     * The same alert routed to a different model is a different narrative.
     *
     * <p>A payload-only cache key would serve the cheap model's sentences under the frontier
     * model's name, which puts a model's provenance against text it never wrote.
     */
    @Test
    void doesNotReuseACheapModelsTextForAFrontierRouting() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);

        Narrative cheap = service.describe(simple(alert));
        Narrative expensive = service.describe(complex(alert));

        assertThat(provider.callCount()).isEqualTo(2);
        assertThat(expensive.status()).isEqualTo(NarrativeStatus.GENERATED);
        assertThat(expensive.evidenceHash()).isNotEqualTo(cheap.evidenceHash());
    }

    @Test
    void evictsTheColdestNarrativeWhenTheCacheIsFull() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeConfig tiny = new NarrativeConfig(
                true,
                NarrativeConfig.Routing.defaults(),
                NarrativeConfig.Models.defaults(),
                NarrativeConfig.Prompt.defaults(),
                new NarrativeConfig.Cache(1));
        NarrativeService service = new NarrativeService(tiny, List.of(provider));
        Alert first = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);
        Alert second = TestAlerts.layering(5, TestAlerts.OPEN_NANOS, 300_000_000L);

        service.describe(simple(first));
        service.describe(simple(second));
        Narrative firstAgain = service.describe(simple(first));

        assertThat(firstAgain.status())
                .as("the first entry was evicted by the second")
                .isEqualTo(NarrativeStatus.GENERATED);
        assertThat(provider.callCount()).isEqualTo(3);
        assertThat(service.cache().size()).isEqualTo(1);
    }

    // --- degradation ----------------------------------------------------------------

    /**
     * The default way this repository runs: no credentials, so no provider is constructed.
     *
     * <p>Every alert still has its severity, its span and its evidence -- all computed before this
     * package was involved. Losing the prose costs a paragraph, not a feature.
     */
    @Test
    void degradesWhenNoProviderIsConfigured() {
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of());

        Narrative narrative = service.describe(simple(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L)));

        assertThat(narrative.status()).isEqualTo(NarrativeStatus.UNAVAILABLE);
        assertThat(narrative.text()).isEmpty();
        assertThat(narrative.detail()).contains("no client is configured for provider 'anthropic'");
        assertThat(narrative.cost().billed()).isFalse();
        assertThat(narrative.cost().costMicros()).isZero();
        // Routed anyway: which model it *would* have gone to is worth recording.
        assertThat(narrative.cost().tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(service.configuredProviders()).isEmpty();
    }

    @Test
    void degradesWhenTheVendorIsUnreachable() {
        RecordingLanguageModel broken = new RecordingLanguageModel("anthropic")
                .failingWith(new LanguageModelException("anthropic was unreachable: connection reset"));
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(broken));

        Narrative narrative = service.describe(simple(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L)));

        assertThat(narrative.status()).isEqualTo(NarrativeStatus.UNAVAILABLE);
        assertThat(narrative.detail()).isEqualTo("anthropic was unreachable: connection reset");
    }

    @Test
    void degradesWhenGenerationIsSwitchedOff() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeConfig disabled = new NarrativeConfig(
                false,
                NarrativeConfig.Routing.defaults(),
                NarrativeConfig.Models.defaults(),
                NarrativeConfig.Prompt.defaults(),
                NarrativeConfig.Cache.defaults());
        NarrativeService service = new NarrativeService(disabled, List.of(provider));

        Narrative narrative = service.describe(simple(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L)));

        assertThat(narrative.status()).isEqualTo(NarrativeStatus.UNAVAILABLE);
        assertThat(narrative.detail()).contains("disabled");
        assertThat(provider.callCount())
                .as("switched off means no call, not a call discarded")
                .isZero();
    }

    /** A failure must not poison the cache: the vendor coming back has to be enough to recover. */
    @Test
    void doesNotCacheAnUnavailableNarrative() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService broken = new NarrativeService(
                NarrativeConfig.defaults(),
                List.of(new RecordingLanguageModel("anthropic")
                        .failingWith(new LanguageModelException("rate limited"))));
        Alert alert = TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L);

        assertThat(broken.describe(simple(alert)).status()).isEqualTo(NarrativeStatus.UNAVAILABLE);
        assertThat(broken.cache().size()).isZero();

        // A second service standing in for the vendor recovering.
        NarrativeService recovered = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));
        assertThat(recovered.describe(simple(alert)).status()).isEqualTo(NarrativeStatus.GENERATED);
    }

    // --- what the provider is actually sent -----------------------------------------

    @Test
    void sendsTheRoutedModelAndTheStandingInstructions() {
        RecordingLanguageModel provider = new RecordingLanguageModel("anthropic");
        NarrativeService service = new NarrativeService(NarrativeConfig.defaults(), List.of(provider));

        service.describe(complex(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L)));

        CompletionRequest sent = provider.calls().get(0);
        assertThat(sent.model().modelId()).isEqualTo("claude-opus-5");
        assertThat(sent.system()).contains("legal determination");
        assertThat(sent.userPrompt()).contains("spoofing", "order 77");
    }

    private static NarrativeConfig configWith(ModelSpec simple, ModelSpec complex) {
        return new NarrativeConfig(
                true,
                NarrativeConfig.Routing.defaults(),
                new NarrativeConfig.Models(simple, complex),
                NarrativeConfig.Prompt.defaults(),
                NarrativeConfig.Cache.defaults());
    }
}
