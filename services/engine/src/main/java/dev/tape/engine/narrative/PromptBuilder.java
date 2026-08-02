package dev.tape.engine.narrative;

import dev.tape.engine.book.BookLevel;
import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.surveillance.Alert;
import dev.tape.engine.surveillance.Evidence;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Turns a {@link NarrativeRequest} into the two strings a provider is sent.
 *
 * <p>Pure and deterministic: the same request always produces byte-identical prompts. That is what
 * makes the cache key honest -- see {@link EvidenceDigest} -- and it is also the only reproducible
 * thing about this whole layer, so it is worth keeping.
 *
 * <p>The system prompt is the third of the three guardrails named in this package's javadoc, and
 * the weakest of them: a prompt is a request, and a request can be ignored. It is here to improve
 * the text, not to hold the boundary. The boundary is held by
 * {@link NarrativeService#describe}'s return type, which has no way to express an alert.
 *
 * <p>Everything is rendered as labelled plain text rather than JSON. Faithfulness is not the
 * difference -- every field of the evidence payload appears either way -- but braces and quotes are
 * input tokens spent on syntax, and the cost of that is the number this feature is judged on.
 *
 * <p>Stateless and thread-safe.
 */
public final class PromptBuilder {

    /**
     * The standing instructions.
     *
     * <p>Three things in here are load-bearing rather than stylistic, and none should be trimmed
     * for token count:
     *
     * <ul>
     *   <li><b>"State only what is in the evidence."</b> Everything a reviewer will act on comes
     *       from a deterministic rule; an invented price makes the whole alert unusable.
     *   <li><b>The refusal to speculate about intent.</b> Manipulation intent is a legal
     *       determination, and the prompt says so in those words. It is also literally
     *       undecidable from this data: LOBSTER carries no participant identity, so nothing here
     *       can even establish that one actor placed two orders.
     *   <li><b>"Do not include internal or system XML tags."</b> Written generically rather than
     *       naming a specific tag, and paired with the absence of any "do not think" instruction:
     *       telling a reasoning model not to reason makes tag leakage into the visible reply more
     *       likely, not less.
     * </ul>
     */
    private static final String SYSTEM =
            """
            You explain market-surveillance alerts to a human reviewer.

            Every alert you are shown was produced by a deterministic rule-based detector before it \
            reached you. You are not the detector. You cannot raise an alert, withdraw one, change \
            its severity, or decide whether it was correctly raised; all of that is already settled \
            and nothing you write changes it. Your only job is to describe, in plain English, what \
            the evidence says happened.

            Write two to four sentences, for a reviewer who is about to watch the order book replay \
            at this moment.

            Rules:
            - State only what is in the evidence given to you. Every timestamp, order ID, price, \
            size and count you write must appear in the input. If something is not there, leave it \
            out. Do not round, extrapolate, or fill a gap with what usually happens.
            - Be specific. Name the actual times, order IDs, prices and sizes instead of describing \
            them in general terms.
            - Do not speculate about intent, motive, or state of mind. Do not write that an order \
            was placed "to create a false impression", "with no intention to trade", or "in order \
            to" anything. Whether conduct was manipulative is a legal determination made by people \
            with evidence you do not have -- starting with who placed the orders, which this data \
            does not record at all. It is not a model output. Describe the conduct and leave the \
            characterisation alone.
            - Do not attribute activity to a participant, a firm, or "a trader". The data contains \
            no participant identity. Say what the orders did, not who did it.
            - Do not judge whether the detector was right, suggest the alert be dismissed, or \
            recommend an action.
            - Prose only. No preamble, no heading, no bullet points, no markdown.
            - Do not include internal or system XML tags in your response.
            """;

    /** Zero-padded nanoseconds. ROOT locale: a prompt must not change with the host's language. */
    private static final DateTimeFormatter TIME_OF_DAY = DateTimeFormatter.ofPattern("HH:mm:ss.SSSSSSSSS", Locale.ROOT);

    /** Nanoseconds in a day. A session timestamp outside this is not a time of day. */
    private static final long NANOS_PER_DAY = 86_400L * 1_000_000_000L;

    /** LOBSTER prices are in 1/10000 of a dollar -- docs/data-format.md §5. */
    private static final int PRICE_SCALE = 4;

    /**
     * Mid is carried as {@code bestBid + bestAsk} undivided, so one half-tick is 1/20000 of a
     * dollar. Multiplying by 5 rescales to 1/100000 without ever dividing, which is what keeps the
     * half-cent case exact.
     */
    private static final long HALF_TICK_TO_SCALE_5 = 5L;

    private static final int MID_SCALE = 5;

    private final NarrativeConfig.Prompt config;

    public PromptBuilder(NarrativeConfig config) {
        Objects.requireNonNull(config, "config");
        this.config = config.prompt();
    }

    /** The standing instructions. Constant, so it is identical across every call and every model. */
    public String system() {
        return SYSTEM;
    }

    /** The alert, its evidence, and the book around it. */
    public String user(NarrativeRequest request) {
        Objects.requireNonNull(request, "request");
        Alert alert = request.alert();
        StringBuilder out = new StringBuilder(1_024);

        out.append("ALERT\n")
                .append("  instrument: ")
                .append(request.symbol())
                .append(" on ")
                .append(request.sessionDate())
                .append('\n')
                .append("  detector: ")
                .append(alert.type().wireName())
                .append('\n')
                .append("  severity: ")
                .append(alert.severity())
                .append('\n')
                .append("  detector's own one-line summary: ")
                .append(alert.summary())
                .append('\n')
                .append("  began at ")
                .append(time(alert.timestampStartNanos()))
                .append(" (message ")
                .append(alert.seqStart())
                .append(")\n")
                .append("  ended at ")
                .append(time(alert.timestampEndNanos()))
                .append(" (message ")
                .append(alert.seqEnd())
                .append(")\n")
                .append("  elapsed: ")
                .append(alert.durationNanos() / 1_000_000L)
                .append(" ms across ")
                .append(alert.seqSpan())
                .append(" messages\n\n");

        out.append("EVIDENCE\n");
        appendEvidence(out, alert.evidence());

        out.append('\n').append("ORDER BOOK when the pattern ended\n");
        appendBook(out, request.book());

        out.append('\n').append("Describe what happened, following the rules you were given.\n");
        return out.toString();
    }

    // --- evidence -------------------------------------------------------------------

    /**
     * Switching on the sealed interface, so a sixth detector fails to compile here rather than
     * being sent to a model as an alert with no evidence at all.
     */
    private void appendEvidence(StringBuilder out, Evidence evidence) {
        switch (evidence) {
            case Evidence.Layering layering -> appendLayering(out, layering);
            case Evidence.Spoofing spoofing -> appendSpoofing(out, spoofing);
            case Evidence.QuoteStuffing stuffing -> appendQuoteStuffing(out, stuffing);
            case Evidence.MomentumIgnition ignition -> appendMomentumIgnition(out, ignition);
            case Evidence.MarkingTheClose close -> appendMarkingTheClose(out, close);
        }
    }

    private void appendLayering(StringBuilder out, Evidence.Layering layering) {
        out.append("  a stack of ")
                .append(layering.orders().size())
                .append(" limit orders resting on the ")
                .append(resting(layering.side().name()))
                .append(", built over ")
                .append(layering.placementSpanNanos() / 1_000_000L)
                .append(" ms\n");
        List<Evidence.LayeredOrder> orders = layering.orders();
        int shown = Math.min(orders.size(), config.maxEvidenceOrders());
        for (int i = 0; i < shown; i++) {
            Evidence.LayeredOrder order = orders.get(i);
            out.append("    order ")
                    .append(order.orderId())
                    .append(": ")
                    .append(order.shares())
                    .append(" shares at ")
                    .append(price(order.priceTicks()))
                    .append(", placed by message ")
                    .append(order.placedSeq());
            if (order.cancelledSeq() >= 0) {
                out.append(", cancelled by message ").append(order.cancelledSeq());
            } else {
                out.append(", still resting when the alert fired");
            }
            out.append('\n');
        }
        if (orders.size() > shown) {
            out.append("    (").append(orders.size() - shown).append(" further orders in the stack, not listed)\n");
        }
        out.append("  then a ")
                .append(layering.tradeShares())
                .append("-share trade at ")
                .append(price(layering.tradePriceTicks()))
                .append(" on the opposite side (message ")
                .append(layering.tradeSeq())
                .append(")\n")
                .append("  then ")
                .append(layering.cancelledOrders())
                .append(" of the ")
                .append(layering.orders().size())
                .append(" stacked orders were cancelled, a fraction of ")
                .append(ratio(layering.cancelledFraction()))
                .append('\n');
    }

    private void appendSpoofing(StringBuilder out, Evidence.Spoofing spoofing) {
        out.append("  order ")
                .append(spoofing.orderId())
                .append(": ")
                .append(spoofing.shares())
                .append(" shares resting on the ")
                .append(resting(spoofing.side().name()))
                .append(" at ")
                .append(price(spoofing.priceTicks()))
                .append(", ")
                .append(spoofing.distanceFromTouchTicks() / 100L)
                .append(" cents inside the touch\n")
                .append("  size at that price before it arrived: ")
                .append(spoofing.levelSharesBefore())
                .append(" shares, so the order was ")
                .append(ratio(spoofing.sizeMultiple()))
                .append(" times what was already displayed\n")
                .append("  it rested for ")
                .append(spoofing.lifetimeNanos() / 1_000_000L)
                .append(" ms and was then cancelled\n")
                .append("  mid price over that interval: ")
                .append(mid(spoofing.midBeforeHalfTicks()))
                .append(" to ")
                .append(mid(spoofing.midAfterHalfTicks()))
                .append(", a move of ")
                .append(mid(spoofing.midMoveHalfTicks()))
                .append(" in the direction the order was on\n");
    }

    private void appendQuoteStuffing(StringBuilder out, Evidence.QuoteStuffing stuffing) {
        out.append("  ")
                .append(stuffing.messages())
                .append(" order messages at the single price ")
                .append(price(stuffing.priceTicks()))
                .append(" on the ")
                .append(resting(stuffing.side().name()))
                .append(", within a ")
                .append(stuffing.windowNanos() / 1_000_000L)
                .append(" ms window\n")
                .append("  of those, ")
                .append(stuffing.cancels())
                .append(" were cancellations and ")
                .append(stuffing.executions())
                .append(" were executions, a fill ratio of ")
                .append(ratio(stuffing.fillRatio()))
                .append('\n')
                .append("  note: activity here is grouped by price level, not by participant. ")
                .append("This data records no participant identity, so these messages are not known ")
                .append("to have come from one source.\n");
    }

    private void appendMomentumIgnition(StringBuilder out, Evidence.MomentumIgnition ignition) {
        out.append("  a burst of ")
                .append(ignition.burstTrades())
                .append(" trades totalling ")
                .append(ignition.burstShares())
                .append(" shares, aggressing against the ")
                .append(resting(ignition.burstSide().name()))
                .append(", over ")
                .append(ignition.burstSpanNanos() / 1_000_000L)
                .append(" ms\n")
                .append("  the mid price moved ")
                .append(mid(ignition.midMoveHalfTicks()))
                .append(" in the direction of that aggression\n")
                .append("  in the following ")
                .append(ignition.reversalDelayNanos() / 1_000_000L)
                .append(" ms, ")
                .append(ignition.reversalShares())
                .append(" shares traded net in the opposite direction -- ")
                .append(ratio(ignition.reversalFraction()))
                .append(" of the burst size\n");
    }

    private void appendMarkingTheClose(StringBuilder out, Evidence.MarkingTheClose close) {
        out.append("  over the final ")
                .append(close.windowNanos() / 60_000_000_000L)
                .append(" minutes of the session\n")
                .append("  aggressive buying: ")
                .append(close.closingBuyShares())
                .append(" shares; ")
                .append("aggressive selling: ")
                .append(close.closingSellShares())
                .append(" shares\n")
                .append("  that is ")
                .append(close.closingSharesPerMinute())
                .append(" shares per minute against a session baseline of ")
                .append(close.baselineSharesPerMinute())
                .append(" -- a multiple of ")
                .append(ratio(close.volumeMultiple()))
                .append('\n')
                .append("  one-sided imbalance in the window: ")
                .append(ratio(close.imbalance()))
                .append(", leaning towards trades that hit the ")
                .append(resting(close.dominantSide().name()))
                .append('\n')
                .append("  note: this rule describes aggregate flow. It names no individual orders.\n");
    }

    // --- book -----------------------------------------------------------------------

    private void appendBook(StringBuilder out, BookSnapshot book) {
        List<BookLevel> asks = book.asks();
        List<BookLevel> bids = book.bids();
        if (asks.isEmpty() && bids.isEmpty()) {
            out.append("  (not available)\n");
            return;
        }
        // Asks descending so the ladder reads the way it does on screen: the touch in the middle.
        int askDepth = Math.min(asks.size(), config.bookLevels());
        for (int i = askDepth - 1; i >= 0; i--) {
            out.append("    ask ")
                    .append(price(asks.get(i).priceTicks()))
                    .append("  ")
                    .append(asks.get(i).shares())
                    .append(" shares\n");
        }
        int bidDepth = Math.min(bids.size(), config.bookLevels());
        for (int i = 0; i < bidDepth; i++) {
            out.append("    bid ")
                    .append(price(bids.get(i).priceTicks()))
                    .append("  ")
                    .append(bids.get(i).shares())
                    .append(" shares\n");
        }
    }

    // --- formatting -----------------------------------------------------------------

    /**
     * Names the side a resting order sits on, spelled out.
     *
     * <p>{@code Side} is the single most misread field in this data -- it names the resting order,
     * never the aggressor -- so it is expanded here rather than passed through as a bare enum
     * name that a model could read either way.
     */
    private static String resting(String side) {
        return "BUY".equals(side) ? "bid side" : "ask side";
    }

    private static String time(long timestampNanos) {
        if (timestampNanos < 0 || timestampNanos >= NANOS_PER_DAY) {
            return timestampNanos + " ns after midnight";
        }
        return LocalTime.ofNanoOfDay(timestampNanos).format(TIME_OF_DAY);
    }

    private static String price(long priceTicks) {
        return decimal(priceTicks, PRICE_SCALE);
    }

    private static String mid(long halfTicks) {
        return decimal(halfTicks * HALF_TICK_TO_SCALE_5, MID_SCALE);
    }

    /** Integer-scaled money as a decimal string. No {@code double} touches a price -- AGENTS.md §4. */
    private static String decimal(long scaledValue, int scale) {
        long divisor = 1L;
        for (int i = 0; i < scale; i++) {
            divisor *= 10L;
        }
        String sign = scaledValue < 0 ? "-" : "";
        long magnitude = Math.abs(scaledValue);
        return sign + (magnitude / divisor) + "." + padded(magnitude % divisor, scale);
    }

    private static String padded(long fraction, int width) {
        String digits = Long.toString(fraction);
        return "0".repeat(Math.max(0, width - digits.length())) + digits;
    }

    /** A derived ratio, three decimals. Not money, so a {@code double} is honest here. */
    private static String ratio(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }
}
