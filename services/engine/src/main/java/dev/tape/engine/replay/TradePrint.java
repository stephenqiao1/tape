package dev.tape.engine.replay;

import dev.tape.engine.model.Side;
import java.util.Objects;

/**
 * One execution, as it would appear on a tape.
 *
 * @param seq seq of the message that produced it, so a client can tie a print back to the data.
 * @param timestampNanos when it happened, nanoseconds after midnight. The message's own timestamp,
 *     not the frame's -- several prints in one frame keep their individual times.
 * @param priceTicks trade price in 1/10000 of a dollar.
 * @param shares shares traded.
 * @param aggressorSide the side that <em>initiated</em> the trade. LOBSTER's direction column names
 *     the resting order, and the aggressor traded the other way -- "execution of a sell (buy) limit
 *     order corresponds to a buyer (seller) initiated trade". This field is already flipped, so
 *     signed trade flow is {@code aggressorSide == BUY ? +shares : -shares} with no further
 *     reasoning. See {@link Side} and {@code docs/data-format.md} §6.
 * @param hidden true when the resting order was non-displayed (LOBSTER type 5). Hidden executions
 *     move no visible level, so they appear here and never in a {@link DeltaFrame}. A client
 *     computing volume must count them; a client redrawing the book must not.
 */
public record TradePrint(
        long seq, long timestampNanos, long priceTicks, int shares, Side aggressorSide, boolean hidden) {

    public TradePrint {
        Objects.requireNonNull(aggressorSide, "aggressorSide");
        if (shares < 0) {
            throw new IllegalArgumentException("shares must not be negative, got: " + shares);
        }
    }
}
