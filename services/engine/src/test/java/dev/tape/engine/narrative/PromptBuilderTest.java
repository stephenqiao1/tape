package dev.tape.engine.narrative;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.surveillance.Alert;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What the model is actually shown, and what it is told not to do.
 *
 * <p>The system prompt is the weakest of the three guardrails -- it is a request, not a type -- but
 * it is the one that decides whether the prose is usable, so the clauses that carry weight are
 * pinned here. Deleting the intent clause would be a silent change to what this feature claims,
 * and this is what makes it a loud one.
 */
class PromptBuilderTest {

    private static final PromptBuilder PROMPTS = new PromptBuilder(NarrativeConfig.defaults());

    private static final BookSnapshot BOOK = new BookSnapshot(
            List.of(new BookLevel(5_857_900L, 400L), new BookLevel(5_857_600L, 300L)),
            List.of(new BookLevel(5_858_200L, 500L), new BookLevel(5_858_500L, 700L)));

    private static String promptFor(Alert alert) {
        return PROMPTS.user(
                new NarrativeRequest("AAPL", LocalDate.of(2012, 6, 21), alert, BOOK, new AlertComplexity(1, 1L, 1)));
    }

    // --- the standing instructions ----------------------------------------------------

    @Test
    void refusesTheModelTheQuestionOfIntent() {
        String system = PROMPTS.system();

        assertThat(system)
                .contains("Do not speculate about intent")
                .contains("legal determination")
                .contains("not a model output");
    }

    @Test
    void tellsTheModelItCannotChangeTheFinding() {
        assertThat(PROMPTS.system())
                .contains("You are not the detector")
                .contains("cannot raise an alert, withdraw one, change its severity");
    }

    @Test
    void confinesTheModelToTheEvidenceItWasGiven() {
        assertThat(PROMPTS.system())
                .contains("State only what is in the evidence")
                .contains("Do not round, extrapolate");
    }

    /** The data has no participant identity, so attributing conduct to anyone is unsupported. */
    @Test
    void forbidsAttributingActivityToAParticipant() {
        assertThat(PROMPTS.system()).contains("no participant identity");
    }

    @Test
    void isIdenticalForEveryCallSoTheCachePrefixIsStable() {
        assertThat(PROMPTS.system()).isEqualTo(new PromptBuilder(NarrativeConfig.defaults()).system());
    }

    // --- the payload ------------------------------------------------------------------

    @Test
    void rendersEveryLayeredOrderWithItsIdPriceAndSize() {
        String prompt = promptFor(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L));

        assertThat(prompt)
                .contains("detector: layering")
                .contains("order 93000: 100 shares at 585.7900")
                // Fourth rung of the ladder: 5_857_900 - 3 * 300 ticks.
                .contains("order 93003: 100 shares at 585.7000")
                .contains("placed by message 93244")
                .contains("cancelled by message 93301")
                .contains("180-share trade at 585.8000");
    }

    @Test
    void rendersPricesAsDecimalsRatherThanRawTicks() {
        String prompt = promptFor(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 185_000_000L));

        // 5_860_000 ticks at 1/10000 of a dollar.
        assertThat(prompt).contains("586.0000").doesNotContain("5860000");
        // Mid is bestBid + bestAsk undivided, so 11_710_000 half-ticks is 585.50000.
        assertThat(prompt).contains("585.50000");
    }

    @Test
    void rendersSessionTimestampsAsATimeOfDay() {
        // 34,200,000,000,000 ns after midnight is 09:30:00.
        assertThat(promptFor(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L))).contains("09:30:00.000000000");
    }

    /**
     * Side names the resting order, never the aggressor -- the single most misread field in this
     * data. Passing the bare enum name through would leave a model to read it either way.
     */
    @Test
    void spellsOutWhichSideOfTheBookAnOrderRestedOn() {
        assertThat(promptFor(TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 1L))).contains("resting on the bid side");
        assertThat(promptFor(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L))).contains("resting on the ask side");
    }

    @Test
    void repeatsTheParticipantCaveatInsideAQuoteStuffingPayload() {
        assertThat(promptFor(TestAlerts.quoteStuffing(50, TestAlerts.OPEN_NANOS, 84_000_000L)))
                .contains("grouped by price level, not by participant")
                .contains("no participant identity");
    }

    @Test
    void boundsHowManyStackedOrdersAreListedIndividually() {
        NarrativeConfig narrow = new NarrativeConfig(
                true,
                NarrativeConfig.Routing.defaults(),
                NarrativeConfig.Models.defaults(),
                new NarrativeConfig.Prompt(5, 2),
                NarrativeConfig.Cache.defaults());
        String prompt = new PromptBuilder(narrow)
                .user(new NarrativeRequest(
                        "AAPL",
                        LocalDate.of(2012, 6, 21),
                        TestAlerts.layering(6, TestAlerts.OPEN_NANOS, 1L),
                        BOOK,
                        new AlertComplexity(6, 1L, 1)));

        assertThat(prompt).contains("order 93000").contains("order 93001").doesNotContain("order 93002");
        assertThat(prompt).contains("(4 further orders in the stack, not listed)");
    }

    // --- the book ---------------------------------------------------------------------

    @Test
    void rendersTheBookAsALadderWithTheTouchInTheMiddle() {
        String prompt = promptFor(TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L));

        int worstAsk = prompt.indexOf("ask 585.8500");
        int bestAsk = prompt.indexOf("ask 585.8200");
        int bestBid = prompt.indexOf("bid 585.7900");
        assertThat(worstAsk).isNotNegative();
        assertThat(bestAsk).isGreaterThan(worstAsk);
        assertThat(bestBid).isGreaterThan(bestAsk);
    }

    @Test
    void saysSoRatherThanInventingABookWhenNoneWasCaptured() {
        String prompt = PROMPTS.user(new NarrativeRequest(
                "AAPL",
                LocalDate.of(2012, 6, 21),
                TestAlerts.spoofing(TestAlerts.OPEN_NANOS, 1L),
                new BookSnapshot(List.of(), List.of()),
                new AlertComplexity(1, 1L, 1)));

        assertThat(prompt).contains("(not available)");
    }

    // --- determinism ------------------------------------------------------------------

    /** The cache key is a hash of these bytes, so a prompt that varied would break the cache. */
    @Test
    void producesByteIdenticalPromptsForTheSameRequest() {
        Alert alert = TestAlerts.layering(4, TestAlerts.OPEN_NANOS, 300_000_000L);

        assertThat(promptFor(alert)).isEqualTo(promptFor(alert));
    }
}
