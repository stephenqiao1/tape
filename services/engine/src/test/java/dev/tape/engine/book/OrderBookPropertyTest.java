package dev.tape.engine.book;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Invariants that must hold for every message sequence, not just the ones we thought to write down.
 *
 * <p>jqwik generates raw random {@link Step}s; {@link Script} turns each into a message that is
 * <em>valid</em> for the book's current state -- a bid below the best ask, a cancel naming an order
 * that actually rests, a partial cancel smaller than what is left. Generating invalid messages and
 * asserting the book rejects them is a different test; this one asserts that a book fed a legal
 * stream never reaches an illegal state.
 *
 * <p>The model kept alongside the book is a plain map, deliberately dumber than the thing under
 * test: it knows totals but nothing about queues, levels or ordering. Agreement between a dumb
 * model and a fast structure is what makes these properties worth running.
 */
class OrderBookPropertyTest {

    private static final long BASE_PRICE_TICKS = 5_850_000L;
    private static final long TICK = 100L;
    private static final int GRID = 40;

    /** One unclamped intent. {@link Script} decides what legal message it becomes. */
    record Step(int kind, int sideBit, int priceSlot, int shares, int victimSlot) {}

    @Provide
    Arbitrary<List<Step>> scripts() {
        Arbitrary<Step> step = Combinators.combine(
                        Arbitraries.integers().between(0, 9),
                        Arbitraries.integers().between(0, 1),
                        Arbitraries.integers().between(0, GRID - 1),
                        Arbitraries.integers().between(1, 500),
                        Arbitraries.integers().between(0, 1_000))
                .as(Step::new);
        return step.list().ofMinSize(1).ofMaxSize(400);
    }

    @Property(tries = 300)
    void bookNeverCrosses(@ForAll("scripts") List<Step> steps) {
        new Script(steps).run((book, model) -> {
            Long bestBid = book.bestBidTicks();
            Long bestAsk = book.bestAskTicks();
            if (bestBid != null && bestAsk != null) {
                assertThat(bestBid)
                        .as("best bid must stay strictly below best ask")
                        .isLessThan(bestAsk);
            }
        });
    }

    @Property(tries = 300)
    void displayedVolumeMatchesEverythingStillResting(@ForAll("scripts") List<Step> steps) {
        new Script(steps).run((book, model) -> {
            assertThat(book.totalShares(Side.BUY)).isEqualTo(model.total(Side.BUY));
            assertThat(book.totalShares(Side.SELL)).isEqualTo(model.total(Side.SELL));
        });
    }

    @Property(tries = 300)
    void idIndexAlwaysMatchesTheSumOfLevelQueueSizes(@ForAll("scripts") List<Step> steps) {
        new Script(steps)
                .run((book, model) -> assertThat(book.queuedOrderCount()).isEqualTo(book.restingOrderCount()));
    }

    @Property(tries = 300)
    void everyLevelInASnapshotHasVolume(@ForAll("scripts") List<Step> steps) {
        new Script(steps).run((book, model) -> {
            BookSnapshot snapshot = book.snapshot(GRID);
            assertThat(snapshot.bids())
                    .allSatisfy(level -> assertThat(level.shares()).isPositive());
            assertThat(snapshot.asks())
                    .allSatisfy(level -> assertThat(level.shares()).isPositive());
        });
    }

    @Property(tries = 300)
    void snapshotLevelsAreOrderedBestFirst(@ForAll("scripts") List<Step> steps) {
        new Script(steps).run((book, model) -> {
            BookSnapshot snapshot = book.snapshot(GRID);
            assertThat(snapshot.bids()).map(BookLevel::priceTicks).isSortedAccordingTo((a, b) -> Long.compare(b, a));
            assertThat(snapshot.asks()).map(BookLevel::priceTicks).isSorted();
        });
    }

    /**
     * Adding then fully cancelling the same order restores the book exactly, however much unrelated
     * traffic happened first. This is the conservation property stated as a round trip.
     */
    @Property(tries = 300)
    void addThenFullCancelLeavesTheBookUnchanged(
            @ForAll("scripts") List<Step> steps, @ForAll("scripts") List<Step> tail) {
        Script script = new Script(steps);
        script.run((book, model) -> {});
        OrderBook book = script.book();

        long bidsBefore = book.totalShares(Side.BUY);
        long asksBefore = book.totalShares(Side.SELL);
        long ordersBefore = book.restingOrderCount();
        int bidLevelsBefore = book.levelCount(Side.BUY);
        int askLevelsBefore = book.levelCount(Side.SELL);

        // Park a new order somewhere legal, then take it straight back off.
        Step probe = tail.get(0);
        Side side = probe.sideBit() == 0 ? Side.BUY : Side.SELL;
        Long price = script.legalPriceFor(side, probe.priceSlot());
        if (price == null) {
            return; // no legal price on that side right now; nothing to assert
        }
        long orderId = script.nextOrderId();
        book.apply(new MarketMessage(
                script.nextSeq(), 1L, EventType.NEW_LIMIT_ORDER, orderId, probe.shares(), price, side));
        book.apply(new MarketMessage(script.nextSeq(), 2L, EventType.DELETE, orderId, probe.shares(), price, side));

        assertThat(book.totalShares(Side.BUY)).isEqualTo(bidsBefore);
        assertThat(book.totalShares(Side.SELL)).isEqualTo(asksBefore);
        assertThat(book.restingOrderCount()).isEqualTo(ordersBefore);
        assertThat(book.levelCount(Side.BUY)).isEqualTo(bidLevelsBefore);
        assertThat(book.levelCount(Side.SELL)).isEqualTo(askLevelsBefore);
    }

    /** An assertion run after every single message, not just at the end of the script. */
    @FunctionalInterface
    private interface Invariant {
        void check(OrderBook book, Model model);
    }

    /** The dumb reference: order id to its side, price and remaining shares. */
    private static final class Model {
        // LinkedHashMap, not HashMap: victim selection walks this, and iteration order must not
        // depend on hashing or the same seed would explore different scripts on different JDKs.
        private final Map<Long, long[]> orders = new LinkedHashMap<>();

        long total(Side side) {
            long sum = 0;
            for (long[] order : orders.values()) {
                if (sideOf(order) == side) {
                    sum += order[2];
                }
            }
            return sum;
        }

        static Side sideOf(long[] order) {
            return order[0] == 1 ? Side.BUY : Side.SELL;
        }
    }

    /** Turns raw {@link Step}s into a legal message stream and drives the book with it. */
    private static final class Script {

        private final List<Step> steps;
        private final OrderBook book = new OrderBook();
        private final Model model = new Model();
        private long seq;
        private long orderId;

        Script(List<Step> steps) {
            this.steps = steps;
        }

        OrderBook book() {
            return book;
        }

        long nextSeq() {
            return ++seq;
        }

        long nextOrderId() {
            return ++orderId;
        }

        void run(Invariant invariant) {
            for (Step step : steps) {
                MarketMessage message = toMessage(step);
                if (message == null) {
                    continue;
                }
                book.apply(message);
                update(message);
                invariant.check(book, model);
            }
        }

        private MarketMessage toMessage(Step step) {
            // Bias towards adds so the book actually fills up rather than staying near empty.
            if (step.kind() <= 4 || model.orders.isEmpty()) {
                Side side = step.sideBit() == 0 ? Side.BUY : Side.SELL;
                Long price = legalPriceFor(side, step.priceSlot());
                if (price == null) {
                    return null;
                }
                return new MarketMessage(
                        nextSeq(), seq, EventType.NEW_LIMIT_ORDER, nextOrderId(), step.shares(), price, side);
            }
            List<Long> ids = new ArrayList<>(model.orders.keySet());
            long victimId = ids.get(step.victimSlot() % ids.size());
            long[] victim = model.orders.get(victimId);
            Side side = Model.sideOf(victim);
            long price = victim[1];
            int remaining = (int) victim[2];

            EventType type =
                    switch (step.kind()) {
                        case 5, 6 -> EventType.PARTIAL_CANCEL;
                        case 7 -> EventType.VISIBLE_EXECUTION;
                        case 8 -> EventType.DELETE;
                        default -> EventType.HIDDEN_EXECUTION;
                    };
            if (type == EventType.HIDDEN_EXECUTION) {
                // Hidden executions never name a resting order; LOBSTER writes order id 0.
                return new MarketMessage(nextSeq(), seq, type, 0L, step.shares(), price, side);
            }
            int shares = type == EventType.DELETE ? remaining : 1 + (step.shares() - 1) % remaining;
            if (type == EventType.PARTIAL_CANCEL && shares == remaining) {
                // A "partial" cancel of the whole order is really a delete; keep the label honest.
                type = EventType.DELETE;
            }
            return new MarketMessage(nextSeq(), seq, type, victimId, shares, price, side);
        }

        /**
         * A price on {@code side} that cannot cross the book, or null if none exists. Real venues
         * reject crossing limit orders; a generator that emitted them would be testing the wrong
         * thing.
         */
        Long legalPriceFor(Side side, int slot) {
            long candidate = BASE_PRICE_TICKS + (long) (slot % GRID) * TICK;
            if (side == Side.BUY) {
                Long bestAsk = book.bestAskTicks();
                if (bestAsk == null) {
                    return candidate;
                }
                long capped = Math.min(candidate, bestAsk - TICK);
                return capped <= 0 ? null : capped;
            }
            Long bestBid = book.bestBidTicks();
            if (bestBid == null) {
                return candidate;
            }
            return Math.max(candidate, bestBid + TICK);
        }

        private void update(MarketMessage message) {
            switch (message.type()) {
                case NEW_LIMIT_ORDER ->
                    model.orders.put(
                            message.orderId(),
                            new long[] {message.side() == Side.BUY ? 1 : -1, message.priceTicks(), message.shares()});
                case PARTIAL_CANCEL, DELETE, VISIBLE_EXECUTION -> {
                    long[] order = model.orders.get(message.orderId());
                    order[2] -= message.shares();
                    if (order[2] == 0) {
                        model.orders.remove(message.orderId());
                    }
                }
                // Hidden executions and halts leave the visible book alone.
                case HIDDEN_EXECUTION, TRADING_HALT -> {}
                case CROSS_TRADE -> throw new IllegalStateException("generator never emits cross trades");
            }
        }
    }
}
