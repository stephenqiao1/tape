package dev.tape.engine.book;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import org.junit.jupiter.api.Test;

/** The rules the book must get exactly right, one at a time. */
class OrderBookTest {

    private static final long BID = 5_853_000L;
    private static final long ASK = 5_859_000L;

    private long seq;

    private MarketMessage msg(EventType type, long orderId, int shares, long priceTicks, Side side) {
        return new MarketMessage(++seq, seq, type, orderId, shares, priceTicks, side);
    }

    private OrderBook bookWithThreeBids() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 200, BID, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 3L, 300, BID, Side.BUY));
        return book;
    }

    // --- price-time priority ---------------------------------------------------------

    @Test
    void queuesOrdersAtAPriceInArrivalOrder() {
        OrderBook book = bookWithThreeBids();

        assertThat(book.queuedOrderIds(Side.BUY, BID)).containsExactly(1L, 2L, 3L);
    }

    @Test
    void partialExecutionReducesSizeButKeepsQueuePosition() {
        OrderBook book = bookWithThreeBids();

        book.apply(msg(EventType.VISIBLE_EXECUTION, 1L, 40, BID, Side.BUY));

        assertThat(book.remainingSharesOf(1L)).isEqualTo(60L);
        assertThat(book.queuedOrderIds(Side.BUY, BID))
                .as("a partially filled order keeps its place at the front")
                .containsExactly(1L, 2L, 3L);
        assertThat(book.totalShares(Side.BUY)).isEqualTo(560L);
    }

    @Test
    void partialCancelReducesSizeButKeepsQueuePosition() {
        OrderBook book = bookWithThreeBids();

        book.apply(msg(EventType.PARTIAL_CANCEL, 2L, 150, BID, Side.BUY));

        assertThat(book.remainingSharesOf(2L)).isEqualTo(50L);
        assertThat(book.queuedOrderIds(Side.BUY, BID)).containsExactly(1L, 2L, 3L);
    }

    @Test
    void reAddedOrderGoesToTheBackOfTheQueue() {
        OrderBook book = bookWithThreeBids();

        book.apply(msg(EventType.DELETE, 1L, 100, BID, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        assertThat(book.queuedOrderIds(Side.BUY, BID))
                .as("losing and regaining size costs time priority")
                .containsExactly(2L, 3L, 1L);
    }

    // --- removal ---------------------------------------------------------------------

    @Test
    void fullExecutionRemovesTheOrderFromLevelAndIndex() {
        OrderBook book = bookWithThreeBids();

        book.apply(msg(EventType.VISIBLE_EXECUTION, 2L, 200, BID, Side.BUY));

        assertThat(book.remainingSharesOf(2L)).as("gone from the id index").isEqualTo(-1L);
        assertThat(book.queuedOrderIds(Side.BUY, BID)).containsExactly(1L, 3L);
        assertThat(book.restingOrderCount()).isEqualTo(2L);
        assertThat(book.queuedOrderCount()).isEqualTo(book.restingOrderCount());
    }

    @Test
    void fullCancelRemovesTheOrderFromLevelAndIndex() {
        OrderBook book = bookWithThreeBids();

        book.apply(msg(EventType.DELETE, 3L, 300, BID, Side.BUY));

        assertThat(book.remainingSharesOf(3L)).isEqualTo(-1L);
        assertThat(book.queuedOrderIds(Side.BUY, BID)).containsExactly(1L, 2L);
    }

    @Test
    void emptyPriceLevelIsRemovedEntirelyRatherThanLeftAsAShell() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        book.apply(msg(EventType.DELETE, 1L, 100, BID, Side.BUY));

        assertThat(book.levelCount(Side.BUY)).isZero();
        assertThat(book.bestBidTicks()).isNull();
        assertThat(book.snapshot(10).bids()).isEmpty();
        assertThat(book.queuedOrderIds(Side.BUY, BID)).isEmpty();
    }

    // --- deltas ----------------------------------------------------------------------

    @Test
    void reportsANewPriceLevelAsAdded() {
        OrderBook book = new OrderBook();

        BookDelta delta = book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        assertThat(delta.change()).isEqualTo(BookDelta.LevelChange.ADDED);
        assertThat(delta.side()).isEqualTo(Side.BUY);
        assertThat(delta.priceTicks()).isEqualTo(BID);
        assertThat(delta.newLevelShares()).isEqualTo(100L);
        assertThat(delta.eventShares()).isEqualTo(100);
        assertThat(delta.touchesBook()).isTrue();
    }

    @Test
    void reportsAGrowingPriceLevelAsUpdatedWithItsNewAggregate() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        BookDelta delta = book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 250, BID, Side.BUY));

        assertThat(delta.change()).isEqualTo(BookDelta.LevelChange.UPDATED);
        assertThat(delta.newLevelShares()).as("aggregate, not the increment").isEqualTo(350L);
    }

    @Test
    void reportsAnEmptiedPriceLevelAsRemovedWithZeroSize() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        BookDelta delta = book.apply(msg(EventType.DELETE, 1L, 100, BID, Side.BUY));

        assertThat(delta.change()).isEqualTo(BookDelta.LevelChange.REMOVED);
        assertThat(delta.newLevelShares()).isZero();
    }

    // --- hidden executions ------------------------------------------------------------

    @Test
    void hiddenExecutionLeavesTheVisibleBookUntouchedButStillEmitsADelta() {
        OrderBook book = bookWithThreeBids();
        long sharesBefore = book.totalShares(Side.BUY);
        int levelsBefore = book.levelCount(Side.BUY);

        BookDelta delta = book.apply(msg(EventType.HIDDEN_EXECUTION, 0L, 75, BID, Side.BUY));

        assertThat(book.totalShares(Side.BUY)).isEqualTo(sharesBefore);
        assertThat(book.levelCount(Side.BUY)).isEqualTo(levelsBefore);
        assertThat(book.queuedOrderIds(Side.BUY, BID)).containsExactly(1L, 2L, 3L);

        assertThat(delta.change()).isEqualTo(BookDelta.LevelChange.NONE);
        assertThat(delta.touchesBook()).isFalse();
        assertThat(delta.type()).isEqualTo(EventType.HIDDEN_EXECUTION);
        assertThat(delta.eventShares())
                .as("the trade size still goes downstream")
                .isEqualTo(75);
        assertThat(delta.priceTicks()).isEqualTo(BID);
    }

    @Test
    void hiddenExecutionAtAPriceWithNoVisibleLevelIsStillFine() {
        OrderBook book = new OrderBook();

        BookDelta delta = book.apply(msg(EventType.HIDDEN_EXECUTION, 0L, 10, BID + 100, Side.BUY));

        assertThat(delta.touchesBook()).isFalse();
        assertThat(book.levelCount(Side.BUY)).isZero();
    }

    // --- the book must never cross -----------------------------------------------------

    @Test
    void rejectsABidThatWouldCrossTheBestAsk() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, ASK, Side.SELL));

        assertThatThrownBy(() -> book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 100, ASK, Side.BUY)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("book crossed");
    }

    @Test
    void rejectsAnAskThatWouldCrossTheBestBid() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        assertThatThrownBy(() -> book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 100, BID - 100, Side.SELL)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("book crossed");
    }

    @Test
    void allowsATouchingButNotCrossedBook() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 100, BID + 100, Side.SELL));

        assertThat(book.bestBidTicks()).isEqualTo(BID);
        assertThat(book.bestAskTicks()).isEqualTo(BID + 100);
    }

    // --- corruption surfaces, never gets absorbed ---------------------------------------

    @Test
    void rejectsAReductionLargerThanTheRestingOrder() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        assertThatThrownBy(() -> book.apply(msg(EventType.VISIBLE_EXECUTION, 1L, 101, BID, Side.BUY)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("which has only 100 resting");
    }

    @Test
    void rejectsAReductionAtAPriceWithNothingOnIt() {
        OrderBook book = new OrderBook();

        assertThatThrownBy(() -> book.apply(msg(EventType.DELETE, 1L, 100, BID, Side.BUY)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("no such price level exists");
    }

    @Test
    void rejectsADuplicateRestingOrderId() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, BID, Side.BUY));

        assertThatThrownBy(() -> book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 50, BID, Side.BUY)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("duplicate resting order id 1");
    }

    @Test
    void refusesCrossTradesRatherThanGuessingTheirSemantics() {
        OrderBook book = new OrderBook();

        assertThatThrownBy(() -> book.apply(msg(EventType.CROSS_TRADE, 1L, 100, BID, Side.BUY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("undocumented column semantics");
    }

    @Test
    void tradingHaltLeavesTheBookExactlyAsItWas() {
        OrderBook book = bookWithThreeBids();
        long before = book.totalShares(Side.BUY);

        BookDelta delta = book.apply(msg(EventType.TRADING_HALT, 0L, 0, -1L, Side.SELL));

        assertThat(book.totalShares(Side.BUY)).isEqualTo(before);
        assertThat(delta.touchesBook()).isFalse();
        assertThat(delta.type()).isEqualTo(EventType.TRADING_HALT);
    }

    // --- unattributed volume -------------------------------------------------------------

    @Test
    void seededVolumeAbsorbsReductionsForOrdersTheBookNeverSaw() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.BUY, BID, 500);

        BookDelta delta = book.apply(msg(EventType.DELETE, 999_999L, 200, BID, Side.BUY));

        assertThat(delta.newLevelShares()).isEqualTo(300L);
        assertThat(book.unmatchedReductions()).isEqualTo(1L);
        assertThat(book.queuedOrderCount()).isEqualTo(book.restingOrderCount());
    }

    @Test
    void rejectsAnUnattributedReductionBiggerThanThePool() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.BUY, BID, 100);

        assertThatThrownBy(() -> book.apply(msg(EventType.DELETE, 999_999L, 101, BID, Side.BUY)))
                .isInstanceOf(BookIntegrityException.class)
                .hasMessageContaining("has never seen");
    }

    @Test
    void knownOrdersAreConsumedBeforeThePoolIsTouched() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.BUY, BID, 500);
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 7L, 100, BID, Side.BUY));

        book.apply(msg(EventType.DELETE, 7L, 100, BID, Side.BUY));

        assertThat(book.totalShares(Side.BUY)).isEqualTo(500L);
        assertThat(book.unmatchedReductions())
                .as("the named order was found, so no pool draw")
                .isZero();
    }

    // --- snapshots -------------------------------------------------------------------------

    @Test
    void snapshotReturnsTopLevelsBestFirstOnBothSides() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 10, BID, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 20, BID - 100, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 3L, 30, BID - 200, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 4L, 40, ASK, Side.SELL));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 5L, 50, ASK + 100, Side.SELL));

        BookSnapshot snapshot = book.snapshot(2);

        assertThat(snapshot.bids()).containsExactly(new BookLevel(BID, 10), new BookLevel(BID - 100, 20));
        assertThat(snapshot.asks()).containsExactly(new BookLevel(ASK, 40), new BookLevel(ASK + 100, 50));
        assertThat(snapshot.bestBid()).isEqualTo(new BookLevel(BID, 10));
        assertThat(snapshot.bestAsk()).isEqualTo(new BookLevel(ASK, 40));
    }

    @Test
    void snapshotIsShorterThanRequestedWhenTheBookIsThin() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 10, BID, Side.BUY));

        BookSnapshot snapshot = book.snapshot(10);

        assertThat(snapshot.bids()).hasSize(1);
        assertThat(snapshot.asks()).isEmpty();
        assertThat(snapshot.bestAsk()).isNull();
    }

    @Test
    void snapshotDoesNotChangeWhenTheBookMovesAfterwards() {
        OrderBook book = new OrderBook();
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 10, BID, Side.BUY));
        BookSnapshot snapshot = book.snapshot(5);

        book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 90, BID, Side.BUY));

        assertThat(snapshot.bids()).containsExactly(new BookLevel(BID, 10));
    }

    @Test
    void rejectsNonPositiveSnapshotDepth() {
        OrderBook book = new OrderBook();

        assertThatThrownBy(() -> book.snapshot(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
