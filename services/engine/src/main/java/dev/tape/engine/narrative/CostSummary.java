package dev.tape.engine.narrative;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a session's narratives cost, and what they would have cost otherwise.
 *
 * <p>Pure arithmetic over recorded telemetry. Nothing here estimates anything: every token count
 * came from a provider's own usage report and every price came from the {@link ModelSpec} the call
 * was actually routed to, so the headline number is a claim that can be checked against an invoice.
 *
 * <h2>The counterfactual</h2>
 *
 * <p>{@link #frontierOnlyMicros()} re-prices the calls that were actually made at the frontier
 * model's rates: same alerts, same prompts, same cache, one model. {@link #routerSavedMicros()} is
 * the difference, and it is the number that says whether routing earns its keep -- if it is small,
 * the router is complexity for nothing.
 *
 * <p>One honest caveat, and it belongs on the dashboard rather than buried here: <b>the
 * counterfactual reuses the observed token counts.</b> Different models tokenise differently, so
 * the frontier model would not have seen exactly these counts for exactly these prompts. The
 * prompts are identical in bytes and the difference between tokenisers is small next to a
 * five-times price ratio, so the number is a good estimate -- but it is an estimate, and calling
 * it anything else would be the kind of confident wrongness this repository is written against.
 *
 * @param narratives how many alerts were considered.
 * @param generated how many reached a provider and cost money.
 * @param cached how many reused an earlier answer.
 * @param unavailable how many produced no text, for any reason.
 * @param inputTokens total input tokens actually billed.
 * @param outputTokens total output tokens actually billed.
 * @param spentMicros what was actually spent.
 * @param frontierOnlyMicros what the same calls would have cost at the frontier model's prices.
 * @param routerSavedMicros {@code frontierOnlyMicros - spentMicros}. Negative would mean the cheap
 *     tier is priced above the frontier tier -- a configuration error rather than a result, and
 *     one worth showing rather than clamping away.
 * @param cacheSavedMicros what the reused answers would have cost had they been generated again,
 *     at the price of the model that first produced them.
 * @param byModel spend split by the model that did the work, ordered by tier then model id.
 * @param latency the distribution over calls that were actually made.
 */
public record CostSummary(
        int narratives,
        int generated,
        int cached,
        int unavailable,
        long inputTokens,
        long outputTokens,
        long spentMicros,
        long frontierOnlyMicros,
        long routerSavedMicros,
        long cacheSavedMicros,
        List<ModelBreakdown> byModel,
        LatencyDistribution latency) {

    public CostSummary {
        byModel = List.copyOf(byModel);
        Objects.requireNonNull(latency, "latency");
    }

    /**
     * One model's share of the spend.
     *
     * @param meanCostMicros spend over count, rounded half up. The "cost per alert by model" line.
     */
    public record ModelBreakdown(
            String provider,
            String modelId,
            ModelTier tier,
            int narratives,
            long inputTokens,
            long outputTokens,
            long spentMicros,
            long meanCostMicros) {

        public ModelBreakdown {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(modelId, "modelId");
            Objects.requireNonNull(tier, "tier");
        }
    }

    /**
     * Round-trip latency over the calls that were made.
     *
     * <p>Nearest-rank percentiles on the sorted samples -- no interpolation, so every reported
     * value is a latency that actually happened. All zero when nothing was called.
     */
    public record LatencyDistribution(int samples, long p50Millis, long p90Millis, long p99Millis, long maxMillis) {

        static final LatencyDistribution EMPTY = new LatencyDistribution(0, 0, 0, 0, 0);

        static LatencyDistribution of(List<Long> latencies) {
            if (latencies.isEmpty()) {
                return EMPTY;
            }
            List<Long> sorted = new ArrayList<>(latencies);
            sorted.sort(Comparator.naturalOrder());
            return new LatencyDistribution(
                    sorted.size(),
                    percentile(sorted, 50),
                    percentile(sorted, 90),
                    percentile(sorted, 99),
                    sorted.get(sorted.size() - 1));
        }

        private static long percentile(List<Long> sorted, int percent) {
            // Nearest rank, 1-based: ceil(p/100 * n), clamped into the list.
            int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
            return sorted.get(Math.min(sorted.size(), Math.max(1, rank)) - 1);
        }
    }

    /**
     * Adds up a session.
     *
     * @param narratives every narrative produced, in any state.
     * @param frontier the model the counterfactual prices against -- the complex tier's model.
     */
    public static CostSummary of(List<Narrative> narratives, ModelSpec frontier) {
        Objects.requireNonNull(narratives, "narratives");
        Objects.requireNonNull(frontier, "frontier");

        int generated = 0;
        int cached = 0;
        int unavailable = 0;
        long inputTokens = 0;
        long outputTokens = 0;
        long spent = 0;
        long frontierOnly = 0;
        long cacheSaved = 0;
        List<Long> latencies = new ArrayList<>();
        // Insertion-ordered so the grouping is deterministic before the final sort.
        Map<String, Accumulator> perModel = new LinkedHashMap<>();

        for (Narrative narrative : narratives) {
            NarrativeCost cost = narrative.cost();
            switch (narrative.status()) {
                case GENERATED -> {
                    generated++;
                    inputTokens += cost.inputTokens();
                    outputTokens += cost.outputTokens();
                    spent += cost.costMicros();
                    frontierOnly += cost.costAtMicros(frontier);
                    latencies.add(cost.latencyMillis());
                    perModel.computeIfAbsent(
                                    cost.provider() + '/' + cost.modelId(),
                                    key -> new Accumulator(cost.provider(), cost.modelId(), cost.tier()))
                            .add(cost);
                }
                case CACHED -> {
                    cached++;
                    cacheSaved += cost.costMicros();
                }
                case UNAVAILABLE -> unavailable++;
            }
        }

        List<ModelBreakdown> breakdown = new ArrayList<>(perModel.size());
        for (Accumulator accumulator : perModel.values()) {
            breakdown.add(accumulator.toBreakdown());
        }
        breakdown.sort(Comparator.comparing(ModelBreakdown::tier).thenComparing(ModelBreakdown::modelId));

        return new CostSummary(
                narratives.size(),
                generated,
                cached,
                unavailable,
                inputTokens,
                outputTokens,
                spent,
                frontierOnly,
                frontierOnly - spent,
                cacheSaved,
                breakdown,
                LatencyDistribution.of(latencies));
    }

    /** Mutable only inside {@link #of}, which is single-threaded over a list it does not publish. */
    private static final class Accumulator {

        private final String provider;
        private final String modelId;
        private final ModelTier tier;
        private int count;
        private long inputTokens;
        private long outputTokens;
        private long spentMicros;

        Accumulator(String provider, String modelId, ModelTier tier) {
            this.provider = provider;
            this.modelId = modelId;
            this.tier = tier;
        }

        void add(NarrativeCost cost) {
            count++;
            inputTokens += cost.inputTokens();
            outputTokens += cost.outputTokens();
            spentMicros += cost.costMicros();
        }

        ModelBreakdown toBreakdown() {
            long mean = count == 0 ? 0 : (spentMicros + count / 2) / count;
            return new ModelBreakdown(provider, modelId, tier, count, inputTokens, outputTokens, spentMicros, mean);
        }
    }
}
