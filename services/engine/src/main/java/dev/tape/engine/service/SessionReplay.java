package dev.tape.engine.service;

import dev.tape.engine.book.BookDelta;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.SessionMessage;
import dev.tape.engine.model.Side;
import dev.tape.engine.model.WindowEdge;

/**
 * The single definition of what applying one session message means.
 *
 * <p>Everything that advances a book goes through here: building snapshots, seeking, and the
 * reference replay a test compares against. That is deliberate. If seeking and snapshotting each
 * had their own loop, a seek could be self-consistently wrong, and the test comparing them would
 * still pass.
 *
 * <p>Stateless and side-effect free apart from the book it is handed, so it stays out of the way of
 * the purity rule while living outside {@code book} -- it knows about a windowed feed, which the
 * core does not.
 */
public final class SessionReplay {

    private SessionReplay() {}

    /**
     * Applies the message, then re-anchors the window edge if the feed reported one.
     *
     * <p>The order matters: the message first, then the edge. LOBSTER's rows are the book after the
     * message, and the edge describes that same after-state.
     */
    public static void apply(OrderBook book, SessionMessage sessionMessage) {
        applyAndReport(book, sessionMessage);
    }

    /**
     * The same step, returning what the message changed.
     *
     * <p>Surveillance needs the delta -- how big the level was after an order joined it, whether a
     * level was removed -- and re-deriving that from the book afterwards would be a second opinion
     * about the same event. There is still exactly one definition of applying a message; this is
     * the one, and {@link #apply} is it with the answer thrown away.
     */
    public static BookDelta applyAndReport(OrderBook book, SessionMessage sessionMessage) {
        BookDelta delta = book.apply(sessionMessage.message());
        WindowEdge edge = sessionMessage.edge();
        if (edge == null) {
            return delta;
        }
        book.discardLevelsWorseThan(Side.SELL, edge.askPriceTicks());
        book.resyncLevel(Side.SELL, edge.askPriceTicks(), edge.askShares());
        book.discardLevelsWorseThan(Side.BUY, edge.bidPriceTicks());
        book.resyncLevel(Side.BUY, edge.bidPriceTicks(), edge.bidShares());
        return delta;
    }
}
