package dev.tape.engine.narrative;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.surveillance.Alert;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The routing rules, at their boundaries.
 *
 * <p>Every threshold is tested on both sides of the line rather than in the middle. A router that
 * is right in the middle of a range and wrong at its edge is a router that spends money on the
 * wrong model for exactly the cases that sit near the threshold -- which, on a real session, is
 * most of them.
 */
class ModelRouterTest {

    private static final NarrativeConfig CONFIG = NarrativeConfig.defaults();
    private static final NarrativeConfig.Routing RULES = CONFIG.routing();

    private final ModelRouter router = new ModelRouter(CONFIG);

    private static AlertComplexity complexity(int orders, long spanNanos, int detectors) {
        return new AlertComplexity(orders, spanNanos, detectors);
    }

    // --- the cheap tier ------------------------------------------------------------

    @Test
    void routesAnIsolatedShortAlertToTheSimpleModel() {
        RoutingDecision decision = router.route(complexity(4, 300_000_000L, 1));

        assertThat(decision.tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(decision.model().modelId()).isEqualTo("claude-haiku-4-5");
        assertThat(decision.reason()).contains("one detector", "4 orders named");
    }

    @Test
    void routesOneBelowTheSimpleOrderCeilingToTheSimpleModel() {
        assertThat(router.route(complexity(RULES.simpleMaxImplicatedOrders() - 1, 1_000L, 1))
                        .tier())
                .isEqualTo(ModelTier.SIMPLE);
    }

    // --- the documented gap --------------------------------------------------------

    @Test
    void resolvesTheGapBetweenTheOrderThresholdsToTheSimpleModel() {
        // Exactly at the simple ceiling: no longer "unambiguously simple", not yet complex.
        RoutingDecision atCeiling = router.route(complexity(RULES.simpleMaxImplicatedOrders(), 1_000L, 1));
        RoutingDecision atComplexFloor = router.route(complexity(RULES.complexMinImplicatedOrders(), 1_000L, 1));

        assertThat(atCeiling.tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(atComplexFloor.tier()).isEqualTo(ModelTier.SIMPLE);
        assertThat(atCeiling.reason()).contains("resolves simple");
    }

    @Test
    void routesOneAboveTheComplexOrderFloorToTheFrontierModel() {
        RoutingDecision decision = router.route(complexity(RULES.complexMinImplicatedOrders() + 1, 1_000L, 1));

        assertThat(decision.tier()).isEqualTo(ModelTier.COMPLEX);
        assertThat(decision.model().modelId()).isEqualTo("claude-opus-5");
        assertThat(decision.reason()).contains("101 orders", "large-cast");
    }

    // --- span ----------------------------------------------------------------------

    @Test
    void routesExactlyAtTheSpanThresholdToTheFrontierModel() {
        assertThat(router.route(complexity(1, RULES.complexMinSpanNanos(), 1)).tier())
                .isEqualTo(ModelTier.COMPLEX);
        assertThat(router.route(complexity(1, RULES.complexMinSpanNanos() - 1, 1))
                        .tier())
                .isEqualTo(ModelTier.SIMPLE);
    }

    // --- overlap -------------------------------------------------------------------

    @Test
    void routesTwoOverlappingDetectorsToTheFrontierModelEvenWhenTinyAndShort() {
        RoutingDecision decision = router.route(complexity(1, 1L, 2));

        assertThat(decision.tier()).isEqualTo(ModelTier.COMPLEX);
        assertThat(decision.reason()).contains("2 detectors overlap");
    }

    /** Overlap is checked first, so its reason is the one recorded even when size also qualifies. */
    @Test
    void reportsTheOverlapRuleWhenSeveralEscalationsApplyAtOnce() {
        RoutingDecision decision = router.route(complexity(500, RULES.complexMinSpanNanos() * 2, 3));

        assertThat(decision.reason()).contains("3 detectors overlap");
    }

    // --- routing across providers ---------------------------------------------------

    /**
     * The point of the provider indirection: which vendor answers is configuration.
     *
     * <p>Nothing in the router, the service or the cost accounting knows the difference between
     * these two -- so pointing a tier at another company is a yml edit, which is the claim the
     * two-adapter design is making.
     */
    @Test
    void routesTiersToDifferentVendorsWhenConfiguredTo() {
        NarrativeConfig split = new NarrativeConfig(
                true,
                NarrativeConfig.Routing.defaults(),
                new NarrativeConfig.Models(
                        new ModelSpec("openai", "a-small-model", 150_000L, 600_000L, 400, ""),
                        new ModelSpec("anthropic", "claude-opus-5", 5_000_000L, 25_000_000L, 2_000, "low")),
                NarrativeConfig.Prompt.defaults(),
                NarrativeConfig.Cache.defaults());
        ModelRouter crossVendor = new ModelRouter(split);

        assertThat(crossVendor.route(complexity(4, 1_000L, 1)).model().provider())
                .isEqualTo("openai");
        assertThat(crossVendor.route(complexity(4, 1_000L, 3)).model().provider())
                .isEqualTo("anthropic");
    }

    // --- what the complexity measurement reads off a real alert ---------------------

    @Test
    void countsTheOrdersALayeringPayloadNames() {
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);

        AlertComplexity measured = AlertComplexity.measure(alert, List.of(alert), 0L);

        assertThat(measured.implicatedOrders()).isEqualTo(4);
        assertThat(measured.spanNanos()).isEqualTo(300_000_000L);
        assertThat(measured.detectors()).isEqualTo(1);
        assertThat(router.route(measured).tier()).isEqualTo(ModelTier.SIMPLE);
    }

    /**
     * Marking the close names no orders and is still complex, because its span is five minutes.
     * The size rule cannot catch it -- which is why span is a separate rule and not a tiebreak.
     */
    @Test
    void escalatesMarkingTheCloseOnSpanDespiteItNamingNoOrders() {
        Alert alert = TestAlerts.markingTheClose(TestAlerts.OPEN_NANOS, 300_000_000_000L);

        AlertComplexity measured = AlertComplexity.measure(alert, List.of(alert), 0L);

        assertThat(measured.implicatedOrders()).isZero();
        assertThat(router.route(measured).tier()).isEqualTo(ModelTier.COMPLEX);
    }

    @Test
    void countsDistinctDetectorsWhoseSpansOverlapWithinTheWindow() {
        Alert layering = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 1_000_000_000L);
        Alert spoofingNearby = TestAlerts.spoofing(TestAlerts.OPEN_NANOS + 1_500_000_000L, 100_000_000L);
        Alert stuffingFarAway = TestAlerts.quoteStuffing(50, TestAlerts.OPEN_NANOS + 600_000_000_000L, 100_000_000L);

        AlertComplexity measured =
                AlertComplexity.measure(layering, List.of(layering, spoofingNearby, stuffingFarAway), 1_000_000_000L);

        // The spoof sits 500 ms past the layering span, inside the 1 s window. The stuffing burst
        // is ten minutes away and is not describing the same moment.
        assertThat(measured.detectors()).isEqualTo(2);
    }

    @Test
    void doesNotCountTheSameDetectorTwiceWhenTwoOfItsAlertsOverlap() {
        Alert first = TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 100_000_000L);
        Alert second = TestAlerts.spoofing(TestAlerts.OPEN_NANOS + 50_000_000L, 100_000_000L);

        assertThat(AlertComplexity.measure(first, List.of(first, second), 0L).detectors())
                .isEqualTo(1);
    }
}
