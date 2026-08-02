package dev.tape.engine.replay;

import dev.tape.engine.book.BookImage;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.Side;
import java.util.ArrayList;
import java.util.List;

/**
 * A message stream built so that frame counts are arithmetic rather than observation.
 *
 * <p>One message every 10 ms of session time, alternating:
 *
 * <ul>
 *   <li><b>odd seq</b> -- a new limit order for 100 shares at {@link #PRICE_TICKS};
 *   <li><b>even seq</b> -- an execution taking 40 of the order added just before it.
 * </ul>
 *
 * <p>Two properties make the counting exact. Every pair leaves 60 shares behind, so the level at
 * {@code PRICE_TICKS} changes in <em>every</em> window that contains a pair -- a window can never
 * come out net-flat and skip its delta. And every even message is an execution, so every such
 * window also has a tape. A tick therefore emits exactly one DELTA and one TRADES frame, and "how
 * many frames does sixty seconds at 10x produce" has one right answer instead of a range.
 *
 * <p>Real market data has neither property, which is exactly why it is the wrong input for this
 * assertion: a golden slice would make the expected count a thing you read off a previous run.
 * Reconstruction correctness against real data is {@code OrderBookGoldenTest}'s job, and it is not
 * this test's.
 */
public final class SyntheticSession {

    /** $585.33, in LOBSTER's 1/10000-dollar ticks. Arbitrary, but a plausible magnitude. */
    public static final long PRICE_TICKS = 5_853_300L;

    /** 100 messages per session second. */
    public static final long MESSAGE_INTERVAL_NANOS = 10_000_000L;

    public static final int ADD_SHARES = 100;
    public static final int EXECUTE_SHARES = 40;

    private SyntheticSession() {}

    /** Message {@code k} sits at {@code k * 10 ms}, so seq and timestamp are interchangeable. */
    public static long timestampOf(long seq) {
        return seq * MESSAGE_INTERVAL_NANOS;
    }

    public static List<SessionMessage> messages(int count) {
        List<SessionMessage> out = new ArrayList<>(count);
        for (int seq = 1; seq <= count; seq++) {
            out.add(new SessionMessage(messageAt(seq), null));
        }
        return out;
    }

    private static MarketMessage messageAt(int seq) {
        boolean isAdd = seq % 2 == 1;
        return new MarketMessage(
                seq,
                timestampOf(seq),
                isAdd ? EventType.NEW_LIMIT_ORDER : EventType.VISIBLE_EXECUTION,
                isAdd ? seq : seq - 1,
                isAdd ? ADD_SHARES : EXECUTE_SHARES,
                PRICE_TICKS,
                Side.BUY);
    }

    /**
     * Liquidity resting before the stream begins: two levels either side of {@link #PRICE_TICKS}.
     *
     * <p>The asks matter -- without them the book has one side and never exercises the crossed
     * check or a two-sided snapshot. The bids below matter because they stay put while the level
     * at {@code PRICE_TICKS} moves, so a delta that reported unchanged levels would be caught.
     */
    public static BookImage openingBook() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.SELL, PRICE_TICKS + 100, 500);
        book.seedLevel(Side.SELL, PRICE_TICKS + 200, 700);
        book.seedLevel(Side.BUY, PRICE_TICKS - 100, 300);
        book.seedLevel(Side.BUY, PRICE_TICKS - 200, 400);
        return book.image();
    }
}
