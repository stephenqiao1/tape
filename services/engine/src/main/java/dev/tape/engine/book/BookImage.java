package dev.tape.engine.book;

import java.util.List;

/**
 * A complete, immutable picture of an {@link OrderBook} -- enough to rebuild it exactly.
 *
 * <p>Unlike {@link BookSnapshot}, which aggregates each level to a single size for display, this
 * keeps every resting order in queue order. That is the difference between "what the book looks
 * like" and "what the book is": a seek that restores from aggregates would lose time priority and
 * could not apply the next cancel, which arrives by order id.
 *
 * <p>The two counters at the end are not decoration. {@code nextSyntheticId} has to be carried
 * because a restored book keeps minting pool ids from where the original left off; if it restarted,
 * a book restored mid-session and a book replayed from the open would allocate different ids for
 * the same later events and stop being comparable. {@code unmatchedReductions} is a data-quality
 * tally that must survive a round trip for the same reason.
 *
 * @param bids bid levels, best (highest) first, each with its queue in priority order.
 * @param asks ask levels, best (lowest) first.
 * @param unmatchedReductions reductions so far that named an order the book had never seen.
 * @param nextSyntheticId the next id {@link OrderBook} will hand to an unattributed pool. Negative.
 */
public record BookImage(List<Level> bids, List<Level> asks, long unmatchedReductions, long nextSyntheticId) {

    public BookImage {
        bids = List.copyOf(bids);
        asks = List.copyOf(asks);
        if (nextSyntheticId >= 0) {
            throw new IllegalArgumentException("synthetic ids are negative, got: " + nextSyntheticId);
        }
    }

    /**
     * One price level and its queue.
     *
     * @param priceTicks the price, in 1/10000 of a dollar.
     * @param orders resting orders, front of the queue first. Never empty -- an empty level is
     *     removed from the book rather than imaged.
     */
    public record Level(long priceTicks, List<Order> orders) {

        public Level {
            orders = List.copyOf(orders);
            if (orders.isEmpty()) {
                throw new IllegalArgumentException("a level with no orders should not exist at " + priceTicks);
            }
        }

        /** Total displayed shares at this price. */
        public long shares() {
            long total = 0;
            for (Order order : orders) {
                total += order.shares();
            }
            return total;
        }
    }

    /**
     * One resting order.
     *
     * <p>A negative {@code orderId} marks unattributed volume -- liquidity that was resting before
     * the stream began. Real venue ids are non-negative ({@link
     * dev.tape.engine.model.MarketMessage} rejects anything else), so the sign is an unambiguous
     * discriminator and costs no extra bytes to encode.
     *
     * @param orderId venue order id, or a negative synthetic id for a pool.
     * @param shares shares still resting.
     */
    public record Order(long orderId, int shares) {

        public Order {
            if (shares <= 0) {
                throw new IllegalArgumentException("a resting order holds at least one share, got: " + shares);
            }
        }

        /** True when this is unattributed volume rather than a real venue order. */
        public boolean isPool() {
            return orderId < 0;
        }
    }
}
