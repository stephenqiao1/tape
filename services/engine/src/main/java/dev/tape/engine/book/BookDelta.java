package dev.tape.engine.book;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.Side;

/**
 * Exactly what one message changed about the book.
 *
 * <p>This is the type that will eventually go over the wire, so it is deliberately small: a
 * receiver holding its own copy of the book can apply it with no other information, and a receiver
 * that only wants the trade tape can read {@link #eventShares()} without touching the book at all.
 *
 * <p>A LOBSTER message affects <b>at most one price level on one side</b> -- it names a single
 * price and a single direction -- so a delta carries a single level change rather than a list.
 * That is a property of this feed, not a general truth: a venue whose messages can touch several
 * levels at once (a cross trade sweeping the book, say) would need this widened. {@link
 * EventType#CROSS_TRADE} is rejected by {@link OrderBook} today precisely because its semantics
 * are undocumented, so no such message can silently produce a wrong single-level delta.
 *
 * @param seq sequence number of the message that caused this, carried through so a receiver can
 *     detect its own gaps.
 * @param type the event that caused the change.
 * @param side side of the book that changed. Meaningless when {@code type} is {@link
 *     EventType#TRADING_HALT}, which carries filler in that column.
 * @param priceTicks the price the message named. For a hidden execution this is the trade price
 *     even though no visible level moved.
 * @param eventShares shares the event itself involved: added, cancelled, or traded. This is the
 *     trade size for executions, including hidden ones.
 * @param newLevelShares total displayed shares remaining at {@code priceTicks} after the change,
 *     or {@code 0} when the level was removed or never existed.
 * @param change what happened to the visible level.
 */
public record BookDelta(
        long seq,
        EventType type,
        Side side,
        long priceTicks,
        int eventShares,
        long newLevelShares,
        LevelChange change) {

    /** What happened to the price level named by a message. */
    public enum LevelChange {
        /** The visible book did not move: a hidden execution, or a trading halt. */
        NONE,
        /** A price level that did not exist now does. */
        ADDED,
        /** A price level changed size but still has volume resting. */
        UPDATED,
        /** A price level dropped to zero volume and was removed from the book entirely. */
        REMOVED
    }

    /** True when the visible book changed and a receiver must apply this delta. */
    public boolean touchesBook() {
        return change != LevelChange.NONE;
    }
}
