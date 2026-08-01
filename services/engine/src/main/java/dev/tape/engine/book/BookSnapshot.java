package dev.tape.engine.book;

import java.util.List;

/**
 * An immutable view of the top N levels of each side, best price first.
 *
 * <p>Both lists are ordered by price priority: {@code bids} descend from the best (highest) bid,
 * {@code asks} ascend from the best (lowest) ask. Either may be shorter than the requested depth
 * -- including empty -- when the book does not have that many occupied levels. No padding, no
 * sentinel prices: a caller that needs LOBSTER's {@code ±9999999999} filler can add it, but the
 * core does not invent levels that do not exist.
 *
 * @param bids up to {@code depth} bid levels, best first.
 * @param asks up to {@code depth} ask levels, best first.
 */
public record BookSnapshot(List<BookLevel> bids, List<BookLevel> asks) {

    /** Defensive copy: a snapshot must not change when the book it came from does. */
    public BookSnapshot {
        bids = List.copyOf(bids);
        asks = List.copyOf(asks);
    }

    /** Best bid, or {@code null} when the bid side is empty. */
    public BookLevel bestBid() {
        return bids.isEmpty() ? null : bids.get(0);
    }

    /** Best ask, or {@code null} when the ask side is empty. */
    public BookLevel bestAsk() {
        return asks.isEmpty() ? null : asks.get(0);
    }
}
