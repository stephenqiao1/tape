package dev.tape.engine.narrative;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The cost arithmetic, including the number the whole design is arguing for.
 *
 * <p>Every expected value here is worked out in the comment beside it, from the token counts and
 * the per-million prices. That is the point: the dashboard's headline is a claim about money, and
 * a test that asserted it against whatever the code produced would prove only that the code is
 * self-consistent.
 */
class CostSummaryTest {

    /** $1.00 in, $5.00 out per million tokens. */
    private static final ModelSpec CHEAP =
            new ModelSpec("anthropic", "claude-haiku-4-5", 1_000_000L, 5_000_000L, 400, "");

    /** $5.00 in, $25.00 out per million tokens. */
    private static final ModelSpec FRONTIER =
            new ModelSpec("anthropic", "claude-opus-5", 5_000_000L, 25_000_000L, 2_000, "low");

    // --- ModelSpec.costMicros --------------------------------------------------------

    @Test
    void pricesACallFromItsTokenCounts() {
        // 1,000 in at $1/MTok = 1,000 micros; 100 out at $5/MTok = 500 micros.
        assertThat(CHEAP.costMicros(1_000L, 100L)).isEqualTo(1_500L);
        // 1,000 in at $5/MTok = 5,000; 100 out at $25/MTok = 2,500.
        assertThat(FRONTIER.costMicros(1_000L, 100L)).isEqualTo(7_500L);
    }

    /**
     * Rounds half up rather than truncating.
     *
     * <p>1 token at $1/MTok is exactly 1 micro; 1 token at $0.40/MTok is 0.4 micros, which
     * truncation would call free. Over hundreds of alerts a per-call downward bias is a dashboard
     * that reads low, which is the wrong direction for a number somebody is going to defend.
     */
    @Test
    void roundsAFractionalMicroRatherThanDiscardingIt() {
        ModelSpec fractional = new ModelSpec("anthropic", "sub-micro", 400_000L, 600_000L, 100, "");

        // 1 * 0.4 + 1 * 0.6 = exactly 1.0 micros.
        assertThat(fractional.costMicros(1L, 1L)).isEqualTo(1L);
        // 1 * 0.4 = 0.4 micros, which rounds to 0 -- but it is 0 by rounding, not by truncation:
        // two such calls cost 1, where truncation would report both as free.
        assertThat(fractional.costMicros(1L, 0L)).isZero();
        assertThat(fractional.costMicros(2L, 0L)).isEqualTo(1L);
    }

    @Test
    void chargesForOutputTokensSpentReasoningBeforeAnswering() {
        // The invoice counts them, so the dashboard has to. 2,000 out at $25/MTok = 50,000 micros.
        assertThat(FRONTIER.costMicros(0L, 2_000L)).isEqualTo(50_000L);
    }

    // --- the summary -----------------------------------------------------------------

    @Test
    void addsUpSpendTokensAndCountsAcrossStatuses() {
        CostSummary summary = CostSummary.of(
                List.of(
                        generated(CHEAP, 1_000L, 100L, 200L),
                        generated(CHEAP, 2_000L, 200L, 300L),
                        generated(FRONTIER, 1_000L, 500L, 900L),
                        cached(CHEAP, 1_000L, 100L),
                        unavailable()),
                FRONTIER);

        assertThat(summary.narratives()).isEqualTo(5);
        assertThat(summary.generated()).isEqualTo(3);
        assertThat(summary.cached()).isEqualTo(1);
        assertThat(summary.unavailable()).isEqualTo(1);
        // Billed tokens only: 1000+2000+1000 in, 100+200+500 out. The cache hit's tokens are not
        // input the vendor processed.
        assertThat(summary.inputTokens()).isEqualTo(4_000L);
        assertThat(summary.outputTokens()).isEqualTo(800L);
        // 1,500 + 3,000 (cheap) + 17,500 (frontier: 1000*5 + 500*25) = 22,000.
        assertThat(summary.spentMicros()).isEqualTo(22_000L);
    }

    /**
     * The counterfactual: the same calls, the same cache, one model.
     *
     * <p>Re-pricing the calls that were actually made rather than imagining a run with no cache.
     * A frontier-only run would have had the same cache hits -- the caching is orthogonal to the
     * routing -- so pricing them into the comparison would inflate the saving with money the
     * router did not save.
     */
    @Test
    void pricesTheCounterfactualAgainstTheFrontierModel() {
        CostSummary summary = CostSummary.of(
                List.of(
                        generated(CHEAP, 1_000L, 100L, 200L),
                        generated(CHEAP, 1_000L, 100L, 200L),
                        generated(FRONTIER, 1_000L, 100L, 900L)),
                FRONTIER);

        // Actual: 1,500 + 1,500 + 7,500.
        assertThat(summary.spentMicros()).isEqualTo(10_500L);
        // All three at frontier prices: 7,500 * 3.
        assertThat(summary.frontierOnlyMicros()).isEqualTo(22_500L);
        assertThat(summary.routerSavedMicros()).isEqualTo(12_000L);
    }

    @Test
    void savesNothingWhenEveryAlertWasRoutedToTheFrontierModelAnyway() {
        CostSummary summary = CostSummary.of(List.of(generated(FRONTIER, 1_000L, 100L, 900L)), FRONTIER);

        assertThat(summary.routerSavedMicros()).isZero();
    }

    @Test
    void countsWhatTheCacheAvoidedSeparatelyFromWhatRoutingSaved() {
        CostSummary summary = CostSummary.of(
                List.of(
                        generated(CHEAP, 1_000L, 100L, 200L),
                        cached(CHEAP, 1_000L, 100L),
                        cached(FRONTIER, 1_000L, 100L)),
                FRONTIER);

        assertThat(summary.spentMicros()).isEqualTo(1_500L);
        // What re-generating the two reused answers would have cost, at their own models' prices.
        assertThat(summary.cacheSavedMicros()).isEqualTo(1_500L + 7_500L);
    }

    @Test
    void splitsSpendByModelWithACostPerNarrative() {
        CostSummary summary = CostSummary.of(
                List.of(
                        generated(CHEAP, 1_000L, 100L, 200L),
                        generated(CHEAP, 3_000L, 300L, 400L),
                        generated(FRONTIER, 1_000L, 100L, 900L)),
                FRONTIER);

        assertThat(summary.byModel()).hasSize(2);
        CostSummary.ModelBreakdown cheap = summary.byModel().get(0);
        assertThat(cheap.tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(cheap.modelId()).isEqualTo("claude-haiku-4-5");
        assertThat(cheap.narratives()).isEqualTo(2);
        // 1,500 + 4,500 = 6,000 over two narratives.
        assertThat(cheap.spentMicros()).isEqualTo(6_000L);
        assertThat(cheap.meanCostMicros()).isEqualTo(3_000L);

        CostSummary.ModelBreakdown frontier = summary.byModel().get(1);
        assertThat(frontier.tier()).isEqualTo(ModelTier.COMPLEX);
        assertThat(frontier.spentMicros()).isEqualTo(7_500L);
    }

    // --- latency ---------------------------------------------------------------------

    @Test
    void reportsPercentilesThatAreLatenciesThatActuallyHappened() {
        List<Narrative> ten = List.of(
                generated(CHEAP, 1L, 1L, 100L),
                generated(CHEAP, 1L, 1L, 200L),
                generated(CHEAP, 1L, 1L, 300L),
                generated(CHEAP, 1L, 1L, 400L),
                generated(CHEAP, 1L, 1L, 500L),
                generated(CHEAP, 1L, 1L, 600L),
                generated(CHEAP, 1L, 1L, 700L),
                generated(CHEAP, 1L, 1L, 800L),
                generated(CHEAP, 1L, 1L, 900L),
                generated(CHEAP, 1L, 1L, 5_000L));

        CostSummary.LatencyDistribution latency = CostSummary.of(ten, FRONTIER).latency();

        assertThat(latency.samples()).isEqualTo(10);
        // Nearest rank, 1-based: p50 is the 5th of 10, p90 the 9th, p99 the 10th.
        assertThat(latency.p50Millis()).isEqualTo(500L);
        assertThat(latency.p90Millis()).isEqualTo(900L);
        assertThat(latency.p99Millis()).isEqualTo(5_000L);
        assertThat(latency.maxMillis()).isEqualTo(5_000L);
    }

    @Test
    void reportsAnEmptyDistributionWhenNothingWasCalled() {
        CostSummary summary = CostSummary.of(List.of(unavailable(), unavailable()), FRONTIER);

        assertThat(summary.latency().samples()).isZero();
        assertThat(summary.latency().p50Millis()).isZero();
        assertThat(summary.spentMicros()).isZero();
        assertThat(summary.frontierOnlyMicros()).isZero();
        assertThat(summary.routerSavedMicros()).isZero();
    }

    @Test
    void summarisesASessionThatWasNeverNarrated() {
        CostSummary summary = CostSummary.of(List.of(), FRONTIER);

        assertThat(summary.narratives()).isZero();
        assertThat(summary.byModel()).isEmpty();
        assertThat(summary.spentMicros()).isZero();
    }

    // --- fixtures --------------------------------------------------------------------

    private static Narrative generated(ModelSpec model, long inputTokens, long outputTokens, long latencyMillis) {
        ModelTier tier = model.equals(CHEAP) ? ModelTier.SIMPLE : ModelTier.COMPLEX;
        return Narrative.generated(
                "text",
                "hash-" + inputTokens + "-" + outputTokens + "-" + latencyMillis + "-" + model.modelId(),
                new NarrativeCost(
                        model.provider(),
                        model.modelId(),
                        tier,
                        inputTokens,
                        outputTokens,
                        latencyMillis,
                        model.costMicros(inputTokens, outputTokens),
                        true));
    }

    private static Narrative cached(ModelSpec model, long inputTokens, long outputTokens) {
        return generated(model, inputTokens, outputTokens, 250L).asCacheHit();
    }

    private static Narrative unavailable() {
        return Narrative.unavailable(
                "hash", new RoutingDecision(ModelTier.SIMPLE, CHEAP, "no provider"), "no client is configured");
    }
}
