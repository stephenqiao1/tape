package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * Every number the narrative layer decides with.
 *
 * <p>Same discipline as {@link dev.tape.engine.surveillance.SurveillanceConfig}, for the same
 * reason: a routing threshold buried in an {@code if} is a threshold nobody can tune and nobody can
 * audit, and the routing thresholds are the entire argument that the router earns its keep.
 *
 * <p>Bound from {@code application.yml} under {@code tape.narrative}. No secrets live here -- API
 * keys and endpoints are read at the Spring edge and handed to the adapters, so this record stays
 * a pure value that a test can construct and a reviewer can read.
 */
public record NarrativeConfig(boolean enabled, Routing routing, Models models, Prompt prompt, Cache cache) {

    private static final long MILLIS = 1_000_000L;
    private static final long SECONDS = 1_000L * MILLIS;

    public NarrativeConfig {
        Objects.requireNonNull(routing, "routing");
        Objects.requireNonNull(models, "models");
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(cache, "cache");
    }

    /**
     * When each rule sends an alert to the frontier model.
     *
     * <p>The brief names two order counts -- under 20 is simple, over 100 is complex -- which
     * leaves a gap, and a gap in a routing rule is a decision somebody has to make rather than a
     * mistake to paper over. <b>The gap resolves to {@link ModelTier#SIMPLE}.</b> An alert of 50
     * orders is still one rule, on one symbol, over a short span; the thing that makes a narrative
     * hard is several rules describing the same moment, not a longer list of prices. Sending the
     * gap to the frontier model would multiply the bill by five for cases the cheap model renders
     * correctly. Both numbers stay configurable so the gap is visible and can be closed from
     * either end.
     *
     * @param simpleMaxImplicatedOrders strictly below this, and with no other signal firing, an
     *     alert is unambiguously simple.
     * @param complexMinImplicatedOrders strictly above this, an alert is complex on size alone.
     * @param complexMinSpanNanos an alert whose implicated activity ran at least this long is
     *     complex. The default sits above every single-rule window in {@code SurveillanceConfig}
     *     except momentum ignition's reversal window and the closing window -- so what it selects
     *     is precisely the two rules whose story takes half a minute or more to tell.
     * @param overlapWindowNanos how far either side of an alert another alert may sit and still
     *     count as describing the same moment.
     */
    public record Routing(
            int simpleMaxImplicatedOrders,
            int complexMinImplicatedOrders,
            long complexMinSpanNanos,
            long overlapWindowNanos) {

        public Routing {
            requirePositive(simpleMaxImplicatedOrders, "simpleMaxImplicatedOrders");
            requirePositive(complexMinImplicatedOrders, "complexMinImplicatedOrders");
            requirePositive(complexMinSpanNanos, "complexMinSpanNanos");
            if (overlapWindowNanos < 0) {
                throw new IllegalArgumentException("overlapWindowNanos must not be negative");
            }
            if (complexMinImplicatedOrders < simpleMaxImplicatedOrders) {
                throw new IllegalArgumentException("complexMinImplicatedOrders " + complexMinImplicatedOrders
                        + " is below simpleMaxImplicatedOrders " + simpleMaxImplicatedOrders
                        + ", which would make an alert simple and complex at once");
            }
        }

        public static Routing defaults() {
            return new Routing(20, 100, 15 * SECONDS, 5 * SECONDS);
        }
    }

    /**
     * The model behind each tier.
     *
     * <p>Both defaults are Anthropic models, and that is a shipped-default choice rather than an
     * architectural one: those are the prices this repository can cite with a date attached. The
     * {@code openai} provider is implemented and wired, and pointing either tier at it is a
     * configuration change with no code change -- which is the property the split-provider design
     * exists to have. {@code docs/ai-architecture.md} shows the yml.
     */
    public record Models(ModelSpec simple, ModelSpec complex) {

        public Models {
            Objects.requireNonNull(simple, "simple");
            Objects.requireNonNull(complex, "complex");
        }

        public ModelSpec forTier(ModelTier tier) {
            return switch (tier) {
                case SIMPLE -> simple;
                case COMPLEX -> complex;
            };
        }

        public static Models defaults() {
            return new Models(
                    // $1.00 / $5.00 per million tokens. Haiku 4.5 does not accept an effort hint,
                    // so it carries none; 400 tokens is generous for two to four sentences.
                    new ModelSpec("anthropic", "claude-haiku-4-5", 1_000_000L, 5_000_000L, 400, ""),
                    // $5.00 / $25.00 per million tokens. Opus 5 thinks by default and max_tokens
                    // caps thinking and reply together, so the ceiling is well above the reply
                    // length; low effort keeps that thinking short for what is a rendering task.
                    new ModelSpec("anthropic", "claude-opus-5", 5_000_000L, 25_000_000L, 2_000, "low"));
        }
    }

    /**
     * How much of the surroundings the model is shown.
     *
     * @param bookLevels levels per side of the book at the moment the pattern ended. Enough to see
     *     where the implicated prices sat relative to the touch, and no more -- a deeper book is
     *     more input tokens for context the narrative does not use.
     * @param maxEvidenceOrders how many individual orders of a stack are listed before the rest
     *     are summarised as a count. A bound, so one pathological ladder cannot inflate a prompt.
     */
    public record Prompt(int bookLevels, int maxEvidenceOrders) {

        public Prompt {
            requirePositive(bookLevels, "bookLevels");
            requirePositive(maxEvidenceOrders, "maxEvidenceOrders");
        }

        public static Prompt defaults() {
            return new Prompt(5, 12);
        }
    }

    /**
     * @param maxEntries narratives held before the least recently used is dropped. A session
     *     produces a few hundred alerts, so this holds a whole day and then some; it is a bound
     *     rather than a tuning knob, and it exists because a cache without one is a leak.
     */
    public record Cache(int maxEntries) {

        public Cache {
            requirePositive(maxEntries, "maxEntries");
        }

        public static Cache defaults() {
            return new Cache(1_024);
        }
    }

    /**
     * The documented defaults.
     *
     * <p>{@code enabled} is true: the switch that actually decides whether anything is generated is
     * whether a provider has credentials, and a system that silently does nothing when configured
     * to work is worse than one that reports every alert as "narrative unavailable" with a reason.
     */
    public static NarrativeConfig defaults() {
        return new NarrativeConfig(true, Routing.defaults(), Models.defaults(), Prompt.defaults(), Cache.defaults());
    }

    private static void requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got: " + value);
        }
    }
}
