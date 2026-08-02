package dev.tape.engine.surveillance;

import dev.tape.engine.book.BookDelta;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.util.Objects;

/**
 * One message, and what the book looked like on either side of it.
 *
 * <p>Both the before and after states are carried rather than only the after. Every rule that
 * measures an effect -- did the price move toward the spoof, did the burst displace the mid --
 * needs the before, and having each detector remember the previous event's after would be the same
 * bookkeeping repeated five times with five chances to get it wrong.
 *
 * @param message the event itself.
 * @param delta exactly what it changed about the book, from the core.
 * @param bestBidTicksBefore best bid before the message was applied, or {@code null} when the bid
 *     side was empty. Null rather than a sentinel because "no bids" and "bids at price zero" are
 *     different claims, and {@link dev.tape.engine.book.OrderBook#bestBidTicks()} already answers
 *     this way.
 * @param bestAskTicksBefore best ask before, or {@code null}.
 * @param bestBidTicksAfter best bid after.
 * @param bestAskTicksAfter best ask after.
 */
public record MarketEvent(
        MarketMessage message,
        BookDelta delta,
        Long bestBidTicksBefore,
        Long bestAskTicksBefore,
        Long bestBidTicksAfter,
        Long bestAskTicksAfter) {

    public MarketEvent {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(delta, "delta");
    }

    public long seq() {
        return message.seq();
    }

    public long timestampNanos() {
        return message.timestampNanos();
    }

    public EventType type() {
        return message.type();
    }

    /** True for a visible or hidden execution. Both are real volume. */
    public boolean isExecution() {
        return message.type() == EventType.VISIBLE_EXECUTION || message.type() == EventType.HIDDEN_EXECUTION;
    }

    /** True for a partial cancellation or a full delete -- liquidity being withdrawn. */
    public boolean isCancellation() {
        return message.type() == EventType.PARTIAL_CANCEL || message.type() == EventType.DELETE;
    }

    public boolean isNewOrder() {
        return message.type() == EventType.NEW_LIMIT_ORDER;
    }

    /**
     * The side that <em>initiated</em> this trade.
     *
     * <p>LOBSTER's direction column names the <em>resting</em> order, so the aggressor traded the
     * other way -- "execution of a sell (buy) limit order corresponds to a buyer (seller) initiated
     * trade". Getting this backwards inverts every directional rule in the package, so it is
     * computed in one place and nothing reads the raw column.
     *
     * @throws IllegalStateException if this is not an execution, where there is no aggressor and a
     *     silently wrong answer would be worse than a loud one.
     */
    public Side aggressorSide() {
        if (!isExecution()) {
            throw new IllegalStateException("no aggressor on a " + message.type() + " at seq " + message.seq());
        }
        return message.side() == Side.BUY ? Side.SELL : Side.BUY;
    }

    /**
     * Mid before the message, in <em>half-ticks</em>: {@code bestBid + bestAsk}, undivided.
     *
     * <p>Undivided so that a mid between two adjacent ticks stays exact. Halving it would need
     * either a rounding rule or a float, and a rounding rule applied to a threshold comparison is a
     * place where a rule quietly changes behaviour at odd prices.
     *
     * @return {@code null} when either side was empty and there is no mid to speak of.
     */
    public Long midBeforeHalfTicks() {
        return mid(bestBidTicksBefore, bestAskTicksBefore);
    }

    /** Mid after the message, in half-ticks. */
    public Long midAfterHalfTicks() {
        return mid(bestBidTicksAfter, bestAskTicksAfter);
    }

    private static Long mid(Long bid, Long ask) {
        return bid == null || ask == null ? null : bid + ask;
    }
}
