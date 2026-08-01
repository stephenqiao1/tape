package dev.tape.engine.book;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A limit order book reconstructed from a stream of messages.
 *
 * <p>Pure: no I/O, no logging, no clock, no randomness, no framework. Everything it knows arrives
 * through {@link #apply}. Two identical message sequences produce two identical books, on any
 * machine, forever -- which is the whole point of {@code AGENTS.md} §1.
 *
 * <h2>Structure</h2>
 *
 * <ul>
 *   <li>Two price-ordered maps, bids descending and asks ascending, so the best price on each side
 *       is the first entry.
 *   <li>Each price level holds an intrusive FIFO queue of resting orders, preserving price-time
 *       priority: earlier arrivals sit closer to the head and are consumed first.
 *   <li>A {@code long -> order} index, because cancels and executions arrive by order id and never
 *       by queue position. Removal is O(1): the index hands back the node, and the node carries its
 *       own links, so nothing is scanned.
 * </ul>
 *
 * <p>The index is a {@link HashMap} and is only ever probed by key -- never iterated -- so its
 * iteration order cannot leak into any output.
 *
 * <h2>Unattributed volume</h2>
 *
 * <p>A book that starts mid-session inherits orders nobody told it about. In the LOBSTER sample,
 * 8,381 messages reduce orders that were resting before the file begins. Such volume is held in a
 * per-level <em>pool</em> order carrying a synthetic negative id, so it is a first-class resting
 * order like any other: it sits in a queue, it is in the index, and it satisfies every invariant.
 * A reduction naming an id the book has never seen consumes from the pool at that price. Real
 * LOBSTER ids are non-negative, so synthetic ids cannot collide with them.
 *
 * <h2>Bounds</h2>
 *
 * <p>Nothing here grows without bound in normal operation: levels are removed the moment they hit
 * zero volume, orders are removed from both the level and the index when fully consumed, and the
 * book's size is therefore bounded by the resting orders actually outstanding. There is no history,
 * no replay buffer and no cache.
 *
 * <p>Not thread-safe, and deliberately so. A book is a single-writer structure; sharing one across
 * threads is a design error, not something to paper over with locks.
 */
public final class OrderBook {

    /** Bids: best is the highest price. */
    private final NavigableMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());

    /** Asks: best is the lowest price. */
    private final NavigableMap<Long, PriceLevel> asks = new TreeMap<>();

    /** Probed by key only, never iterated -- see the class note on determinism. */
    private final Map<Long, RestingOrder> byOrderId = new HashMap<>();

    private long restingOrderCount;
    private long unmatchedReductions;
    private long nextSyntheticId = -1L;

    /**
     * Applies one message and reports exactly what changed.
     *
     * @throws BookIntegrityException if the message cannot be reconciled with the current book --
     *     a reduction bigger than what rests at that price, or a state that would cross the book.
     *     Reconstruction stops rather than continuing from a book known to be wrong.
     * @throws IllegalArgumentException for {@link EventType#CROSS_TRADE}, whose column semantics
     *     LOBSTER does not document (see {@code docs/data-format.md} §9). Guessing would be worse
     *     than refusing.
     */
    public BookDelta apply(MarketMessage message) {
        BookDelta delta =
                switch (message.type()) {
                    case NEW_LIMIT_ORDER -> add(message);
                    case PARTIAL_CANCEL, DELETE, VISIBLE_EXECUTION -> reduce(message);
                    case HIDDEN_EXECUTION -> hidden(message);
                    case TRADING_HALT -> halt(message);
                    case CROSS_TRADE ->
                        throw new IllegalArgumentException(
                                "cross trade (type 6) has undocumented column semantics; refusing to guess at seq "
                                        + message.seq());
                };
        verifyUncrossed(message.seq());
        return delta;
    }

    private BookDelta add(MarketMessage message) {
        NavigableMap<Long, PriceLevel> side = sideOf(message.side());
        PriceLevel level = side.get(message.priceTicks());
        boolean created = level == null;
        if (created) {
            level = new PriceLevel(message.priceTicks());
            side.put(message.priceTicks(), level);
        }

        RestingOrder order = new RestingOrder(message.orderId(), message.priceTicks(), message.side());
        order.remainingShares = message.shares();
        // Time priority: newest goes to the back of the queue.
        level.append(order);

        RestingOrder displaced = byOrderId.put(message.orderId(), order);
        if (displaced != null) {
            throw new BookIntegrityException("duplicate resting order id " + message.orderId() + " at seq "
                    + message.seq() + "; the earlier order is still on the book at " + displaced.priceTicks);
        }
        restingOrderCount++;

        return new BookDelta(
                message.seq(),
                message.type(),
                message.side(),
                message.priceTicks(),
                message.shares(),
                level.shares,
                created ? BookDelta.LevelChange.ADDED : BookDelta.LevelChange.UPDATED);
    }

    private BookDelta reduce(MarketMessage message) {
        NavigableMap<Long, PriceLevel> side = sideOf(message.side());
        PriceLevel level = side.get(message.priceTicks());
        if (level == null) {
            throw new BookIntegrityException("seq " + message.seq() + ": " + message.type() + " of "
                    + message.shares() + " shares at " + message.priceTicks() + " on the " + message.side()
                    + " side, but no such price level exists");
        }

        RestingOrder order = byOrderId.get(message.orderId());
        if (order == null || order.priceTicks != message.priceTicks() || order.side != message.side()) {
            // Pre-existing liquidity: the order was resting before this stream began, so it has no
            // entry in the index. Consume the level's unattributed pool instead.
            unmatchedReductions++;
            consumePool(level, message);
        } else {
            consumeOrder(level, order, message);
        }

        boolean removed = level.isEmpty();
        if (removed) {
            side.remove(message.priceTicks());
        }
        return new BookDelta(
                message.seq(),
                message.type(),
                message.side(),
                message.priceTicks(),
                message.shares(),
                removed ? 0L : level.shares,
                removed ? BookDelta.LevelChange.REMOVED : BookDelta.LevelChange.UPDATED);
    }

    private void consumeOrder(PriceLevel level, RestingOrder order, MarketMessage message) {
        if (order.remainingShares < message.shares()) {
            throw new BookIntegrityException("seq " + message.seq() + ": " + message.type() + " of "
                    + message.shares() + " shares on order " + message.orderId() + ", which has only "
                    + order.remainingShares + " resting");
        }
        // A partial reduction keeps queue position: the node is not unlinked, only shrunk.
        order.remainingShares -= message.shares();
        level.shares -= message.shares();
        if (order.remainingShares == 0) {
            level.unlink(order);
            byOrderId.remove(order.orderId);
            restingOrderCount--;
        }
    }

    private void consumePool(PriceLevel level, MarketMessage message) {
        RestingOrder pool = level.pool;
        if (pool == null || pool.remainingShares < message.shares()) {
            long available = pool == null ? 0L : pool.remainingShares;
            throw new BookIntegrityException("seq " + message.seq() + ": " + message.type() + " of "
                    + message.shares() + " shares names order " + message.orderId()
                    + ", which this book has never seen, and the unattributed pool at " + message.priceTicks()
                    + " holds only " + available + " shares");
        }
        pool.remainingShares -= message.shares();
        level.shares -= message.shares();
        if (pool.remainingShares == 0) {
            level.unlink(pool);
            byOrderId.remove(pool.orderId);
            restingOrderCount--;
        }
    }

    /** Hidden orders are not displayed, so the visible book does not move -- but the trade is real. */
    private BookDelta hidden(MarketMessage message) {
        return new BookDelta(
                message.seq(),
                message.type(),
                message.side(),
                message.priceTicks(),
                message.shares(),
                0L,
                BookDelta.LevelChange.NONE);
    }

    /** A halt leaves the book exactly as it was; LOBSTER duplicates the previous row for it. */
    private BookDelta halt(MarketMessage message) {
        return new BookDelta(
                message.seq(),
                message.type(),
                message.side(),
                message.priceTicks(),
                message.shares(),
                0L,
                BookDelta.LevelChange.NONE);
    }

    /**
     * Seeds unattributed volume at a price, as if it had been resting all along.
     *
     * <p>For starting a book from a snapshot rather than from nothing. The volume joins the back of
     * the queue at that price as a single pool order; it has no real order id, so only an
     * id-less reduction will consume it.
     */
    public void seedLevel(Side side, long priceTicks, long shares) {
        if (shares <= 0) {
            throw new IllegalArgumentException("seeded shares must be positive, got: " + shares);
        }
        NavigableMap<Long, PriceLevel> book = sideOf(side);
        PriceLevel level = book.computeIfAbsent(priceTicks, PriceLevel::new);
        addToPool(level, side, priceTicks, shares);
    }

    /**
     * Replaces everything resting at a price with a single pool of {@code shares}.
     *
     * <p>Resynchronisation from a snapshot: the caller is asserting that this level's true total is
     * {@code shares}, overriding whatever the book had inferred. Any attributed orders at that price
     * are dropped from the index, since after this the book can no longer say which order owns what.
     * Passing {@code 0} removes the level.
     *
     * <p>This exists because a windowed feed cannot describe the edge of its own window -- see
     * {@code docs/data-format.md} §9 and the golden test. It is not a general-purpose setter and
     * should never be called with data the message stream could have supplied.
     */
    public void resyncLevel(Side side, long priceTicks, long shares) {
        if (shares < 0) {
            throw new IllegalArgumentException("resync shares must not be negative, got: " + shares);
        }
        NavigableMap<Long, PriceLevel> book = sideOf(side);
        PriceLevel existing = book.get(priceTicks);
        if (existing != null) {
            dropLevel(book, existing);
        }
        if (shares > 0) {
            PriceLevel level = new PriceLevel(priceTicks);
            book.put(priceTicks, level);
            addToPool(level, side, priceTicks, shares);
        }
    }

    /**
     * Drops every level worse than {@code boundaryPriceTicks} -- below it for bids, above it for
     * asks. Used with {@link #resyncLevel} to re-anchor the far edge of a windowed view.
     */
    public void discardLevelsWorseThan(Side side, long boundaryPriceTicks) {
        NavigableMap<Long, PriceLevel> book = sideOf(side);
        NavigableMap<Long, PriceLevel> doomed = book.tailMap(boundaryPriceTicks, false);
        // Copy the keys first: dropLevel mutates the map we would otherwise be iterating.
        List<Long> prices = new ArrayList<>(doomed.keySet());
        for (Long price : prices) {
            dropLevel(book, book.get(price));
        }
    }

    private void addToPool(PriceLevel level, Side side, long priceTicks, long shares) {
        if (level.pool == null) {
            RestingOrder pool = new RestingOrder(nextSyntheticId--, priceTicks, side);
            level.pool = pool;
            level.append(pool);
            byOrderId.put(pool.orderId, pool);
            restingOrderCount++;
        }
        long total = level.pool.remainingShares + shares;
        if (total > Integer.MAX_VALUE) {
            throw new BookIntegrityException("pooled shares at " + priceTicks + " overflow an int: " + total);
        }
        level.pool.remainingShares = (int) total;
        level.shares += shares;
    }

    private void dropLevel(NavigableMap<Long, PriceLevel> book, PriceLevel level) {
        for (RestingOrder order = level.head; order != null; order = order.next) {
            byOrderId.remove(order.orderId);
            restingOrderCount--;
        }
        book.remove(level.priceTicks);
    }

    /**
     * The top {@code depth} levels of each side, best first.
     *
     * @throws IllegalArgumentException if {@code depth} is not positive.
     */
    public BookSnapshot snapshot(int depth) {
        if (depth <= 0) {
            throw new IllegalArgumentException("depth must be positive, got: " + depth);
        }
        return new BookSnapshot(topOf(bids, depth), topOf(asks, depth));
    }

    private static List<BookLevel> topOf(NavigableMap<Long, PriceLevel> book, int depth) {
        List<BookLevel> out = new ArrayList<>(Math.min(depth, book.size()));
        for (PriceLevel level : book.values()) {
            out.add(new BookLevel(level.priceTicks, level.shares));
            if (out.size() == depth) {
                break;
            }
        }
        return out;
    }

    /** Best bid price in ticks, or {@code null} when there are no bids. */
    public Long bestBidTicks() {
        return bids.isEmpty() ? null : bids.firstKey();
    }

    /** Best ask price in ticks, or {@code null} when there are no asks. */
    public Long bestAskTicks() {
        return asks.isEmpty() ? null : asks.firstKey();
    }

    /** Number of occupied price levels on the given side. */
    public int levelCount(Side side) {
        return sideOf(side).size();
    }

    /** Number of orders in the id index, pool orders included. */
    public long restingOrderCount() {
        return restingOrderCount;
    }

    /** Total displayed shares on the given side. */
    public long totalShares(Side side) {
        long total = 0;
        for (PriceLevel level : sideOf(side).values()) {
            total += level.shares;
        }
        return total;
    }

    /**
     * How many reductions named an order this book never saw. Non-zero is expected for a book
     * seeded mid-session and is a data-quality signal, not an error.
     */
    public long unmatchedReductions() {
        return unmatchedReductions;
    }

    /**
     * Sum of the queue lengths across every level. Equal to {@link #restingOrderCount()} in a
     * consistent book -- exposed so tests can assert that rather than trust it.
     */
    public long queuedOrderCount() {
        long total = 0;
        for (PriceLevel level : bids.values()) {
            total += level.count;
        }
        for (PriceLevel level : asks.values()) {
            total += level.count;
        }
        return total;
    }

    /**
     * A complete picture of this book: every level, every resting order, in queue order.
     *
     * <p>Pure and immutable -- the returned image does not change when the book does.
     */
    public BookImage image() {
        return new BookImage(imageOf(bids), imageOf(asks), unmatchedReductions, nextSyntheticId);
    }

    private static List<BookImage.Level> imageOf(NavigableMap<Long, PriceLevel> book) {
        List<BookImage.Level> levels = new ArrayList<>(book.size());
        for (PriceLevel level : book.values()) {
            List<BookImage.Order> orders = new ArrayList<>(level.count);
            for (RestingOrder order = level.head; order != null; order = order.next) {
                orders.add(new BookImage.Order(order.orderId, order.remainingShares));
            }
            levels.add(new BookImage.Level(level.priceTicks, orders));
        }
        return levels;
    }

    /**
     * Rebuilds a book from an image.
     *
     * <p>The inverse of {@link #image()}: restoring an image and then imaging the result gives the
     * same image back, and a restored book behaves identically to the one it came from -- including
     * which synthetic ids it will hand out next.
     *
     * @throws BookIntegrityException if the image describes a crossed book or repeats an order id.
     */
    public static OrderBook restore(BookImage image) {
        Objects.requireNonNull(image, "image");
        OrderBook book = new OrderBook();
        book.load(image.bids(), Side.BUY);
        book.load(image.asks(), Side.SELL);
        book.unmatchedReductions = image.unmatchedReductions();
        book.nextSyntheticId = image.nextSyntheticId();
        book.verifyUncrossed(-1L);
        return book;
    }

    private void load(List<BookImage.Level> levels, Side side) {
        NavigableMap<Long, PriceLevel> book = sideOf(side);
        for (BookImage.Level imaged : levels) {
            PriceLevel level = new PriceLevel(imaged.priceTicks());
            book.put(imaged.priceTicks(), level);
            for (BookImage.Order imagedOrder : imaged.orders()) {
                RestingOrder order = new RestingOrder(imagedOrder.orderId(), imaged.priceTicks(), side);
                order.remainingShares = imagedOrder.shares();
                level.append(order);
                if (imagedOrder.isPool()) {
                    if (level.pool != null) {
                        throw new BookIntegrityException(
                                "two unattributed pools at " + imaged.priceTicks() + " in one image");
                    }
                    level.pool = order;
                }
                if (byOrderId.put(order.orderId, order) != null) {
                    throw new BookIntegrityException("duplicate order id " + order.orderId + " in image");
                }
                restingOrderCount++;
            }
        }
    }

    /**
     * Order ids resting at a price, in queue order: front of the list is front of the queue.
     *
     * <p>Package-private. Queue <em>position</em> is an implementation detail as far as callers are
     * concerned -- they get aggregates and deltas -- but price-time priority is a behavioural
     * guarantee, and a guarantee nothing can observe is a guarantee nothing can test.
     */
    List<Long> queuedOrderIds(Side side, long priceTicks) {
        PriceLevel level = sideOf(side).get(priceTicks);
        if (level == null) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(level.count);
        for (RestingOrder order = level.head; order != null; order = order.next) {
            ids.add(order.orderId);
        }
        return ids;
    }

    /** Remaining shares on a single resting order, or {@code -1} if the book does not have it. */
    long remainingSharesOf(long orderId) {
        RestingOrder order = byOrderId.get(orderId);
        return order == null ? -1L : order.remainingShares;
    }

    private void verifyUncrossed(long seq) {
        if (bids.isEmpty() || asks.isEmpty()) {
            return;
        }
        long bestBid = bids.firstKey();
        long bestAsk = asks.firstKey();
        if (bestBid >= bestAsk) {
            throw new BookIntegrityException(
                    "book crossed at seq " + seq + ": best bid " + bestBid + " is not below best ask " + bestAsk);
        }
    }

    private NavigableMap<Long, PriceLevel> sideOf(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /**
     * One price point and the queue resting on it.
     *
     * <p>The queue is an intrusive doubly-linked list rather than a {@code Deque} because orders are
     * cancelled from the middle by id, and a deque would have to scan to find them.
     */
    private static final class PriceLevel {

        private final long priceTicks;
        private long shares;
        private int count;
        private RestingOrder head;
        private RestingOrder tail;

        /** Unattributed volume resting at this price, if any. At most one per level. */
        private RestingOrder pool;

        PriceLevel(long priceTicks) {
            this.priceTicks = priceTicks;
        }

        void append(RestingOrder order) {
            if (tail == null) {
                head = order;
            } else {
                tail.next = order;
                order.prev = tail;
            }
            tail = order;
            count++;
            shares += order.remainingShares;
        }

        void unlink(RestingOrder order) {
            if (order.prev == null) {
                head = order.next;
            } else {
                order.prev.next = order.next;
            }
            if (order.next == null) {
                tail = order.prev;
            } else {
                order.next.prev = order.prev;
            }
            order.prev = null;
            order.next = null;
            count--;
            if (order == pool) {
                pool = null;
            }
        }

        boolean isEmpty() {
            return count == 0;
        }
    }

    /** A resting order. Mutable by design: a partial fill must shrink it without losing its place. */
    private static final class RestingOrder {

        private final long orderId;
        private final long priceTicks;
        private final Side side;
        private int remainingShares;
        private RestingOrder prev;
        private RestingOrder next;

        RestingOrder(long orderId, long priceTicks, Side side) {
            this.orderId = orderId;
            this.priceTicks = priceTicks;
            this.side = side;
        }
    }
}
