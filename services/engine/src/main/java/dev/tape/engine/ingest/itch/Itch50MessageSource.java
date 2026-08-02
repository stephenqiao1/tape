package dev.tape.engine.ingest.itch;

import dev.tape.engine.ingest.MessageSource;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.Side;
import java.nio.ByteBuffer;

/**
 * ITCH 5.0 as book-applicable events.
 *
 * <p>{@link Itch50Decoder} reads the wire; this turns what it reads into the normalised shape the
 * order book consumes, which is the same shape a LOBSTER file arrives in. Two things have to happen
 * for that, and both are consequences of ITCH carrying less than LOBSTER does.
 *
 * <h2>1. Enrichment</h2>
 *
 * <p>{@code E}, {@code C}, {@code X}, {@code D} and {@code U} name an order reference and nothing
 * else -- no price, no side. {@code OrderBook.reduce} needs both before it can find a level. So
 * every add is recorded in {@link ItchOrderIndex} and every reduction reads its price and side back
 * out. See that class for why the format leaves this to its reader.
 *
 * <h2>2. Replace becomes two events</h2>
 *
 * <p>A {@code U} is a cancel and an add in one message, and the book has no single operation for
 * that. It is surfaced as <b>two</b> events: a {@link EventType#DELETE} of the original for its
 * full remaining size, then a {@link EventType#NEW_LIMIT_ORDER} at the replacement's price and
 * size. That is not an invention -- it is what LOBSTER itself does to the same message, which is
 * what makes output from the two formats comparable at all.
 *
 * <p>The delete half is where the order index earns its place: the size to remove is the original
 * order's <em>remaining</em> shares, which the {@code U} message does not carry.
 *
 * <h2>Type mapping</h2>
 *
 * <pre>
 *   A, F  -> NEW_LIMIT_ORDER    an order joins the book
 *   X     -> PARTIAL_CANCEL     shares removed, order stays
 *   D     -> DELETE             order gone, for whatever it had left
 *   E, C  -> VISIBLE_EXECUTION  a displayed order traded
 *   P     -> HIDDEN_EXECUTION   a non-displayable order traded; the visible book does not move
 *   U     -> DELETE + NEW_LIMIT_ORDER
 *   S     -> not a book event, and not surfaced here
 * </pre>
 *
 * <p>{@code P} maps to {@code HIDDEN_EXECUTION} because that is exactly what it is: a trade against
 * liquidity that was never displayed, so the visible book is unchanged and only the print is real.
 * LOBSTER's type 5 is the same event seen through the same lens
 * ({@code docs/data-format.md} §3).
 *
 * <h2>Events dropped, and why that is stated rather than hidden</h2>
 *
 * <p>A reduction naming an order this source never saw added is skipped, and counted in
 * {@link #unknownOrderEvents()}. That is not corruption -- it is the normal consequence of starting
 * mid-stream, where orders were already resting before the first byte was read. It is counted
 * because "the parser silently dropped events" and "the parser correctly skipped pre-existing
 * liquidity" look identical from the outside unless somebody publishes the number.
 *
 * <p>Zero allocation on the hot path. Not thread-safe.
 */
public final class Itch50MessageSource implements MessageSource {

    private final Itch50Decoder decoder;
    private final ItchOrderIndex orders;

    private long seq;
    private long timestampNanos;
    private EventType type;
    private long orderId;
    private int shares;
    private long priceTicks;
    private Side side;

    /** A replace still owes its add half. Zero when nothing is pending. */
    private long pendingAddOrderRef;

    private int pendingAddShares;
    private long pendingAddPrice;
    private Side pendingAddSide;

    private long unknownOrderEvents;
    private long replacesExpanded;

    public Itch50MessageSource(ByteBuffer buffer, ItchSymbolFilter filter) {
        this(new Itch50Decoder(buffer, filter), new ItchOrderIndex());
    }

    Itch50MessageSource(Itch50Decoder decoder, ItchOrderIndex orders) {
        this.decoder = decoder;
        this.orders = orders;
    }

    @Override
    public boolean next() {
        // The add half of a replace, owed from the previous call.
        if (pendingAddOrderRef != 0) {
            emitPendingAdd();
            seq++;
            return true;
        }

        while (decoder.next()) {
            if (translate()) {
                seq++;
                return true;
            }
        }
        return false;
    }

    /**
     * Turns the decoder's current message into this cursor's current event.
     *
     * @return false when the message produces no book event -- a system event, or a reduction of an
     *     order that was resting before this stream began.
     */
    private boolean translate() {
        byte messageType = decoder.messageType();
        timestampNanos = decoder.timestampNanos();

        switch (messageType) {
            case Itch50.ADD_ORDER, Itch50.ADD_ORDER_ATTRIBUTED -> {
                orderId = decoder.orderRef();
                shares = decoder.shares();
                priceTicks = decoder.priceTicks();
                side = sideOf(decoder.buySell());
                type = EventType.NEW_LIMIT_ORDER;
                orders.put(orderId, priceTicks, decoder.buySell(), shares);
                return true;
            }
            case Itch50.ORDER_EXECUTED, Itch50.ORDER_EXECUTED_WITH_PRICE -> {
                return reduce(decoder.orderRef(), decoder.shares(), EventType.VISIBLE_EXECUTION);
            }
            case Itch50.ORDER_CANCEL -> {
                return reduce(decoder.orderRef(), decoder.shares(), EventType.PARTIAL_CANCEL);
            }
            case Itch50.ORDER_DELETE -> {
                int slot = orders.find(decoder.orderRef());
                if (slot < 0) {
                    unknownOrderEvents++;
                    return false;
                }
                orderId = decoder.orderRef();
                shares = orders.sharesAt(slot);
                priceTicks = orders.priceAt(slot);
                side = sideOf(orders.sideAt(slot));
                type = EventType.DELETE;
                orders.removeAt(slot);
                return true;
            }
            case Itch50.ORDER_REPLACE -> {
                int slot = orders.find(decoder.orderRef());
                if (slot < 0) {
                    // The original was never seen, so neither half can be built. Not the add half
                    // either: a replacement inherits the original's side, and the U message does
                    // not carry one. Recording the new reference with a guessed side would make
                    // every later event on it wrong on the ask when it belonged on the bid --
                    // a wrong answer, where skipping is only a missing one.
                    unknownOrderEvents++;
                    return false;
                }
                byte originalSide = orders.sideAt(slot);

                // The delete half, for what the original had left -- which the U message does not say.
                orderId = decoder.orderRef();
                shares = orders.sharesAt(slot);
                priceTicks = orders.priceAt(slot);
                side = sideOf(originalSide);
                type = EventType.DELETE;
                orders.removeAt(slot);

                // A replacement keeps the original's side; only price and size may change.
                pendingAddOrderRef = decoder.newOrderRef();
                pendingAddShares = decoder.shares();
                pendingAddPrice = decoder.priceTicks();
                pendingAddSide = sideOf(originalSide);
                orders.put(pendingAddOrderRef, pendingAddPrice, originalSide, pendingAddShares);
                replacesExpanded++;
                return true;
            }
            case Itch50.TRADE_NON_CROSS -> {
                // Non-displayable liquidity: there is nothing in the visible book to reduce, and the
                // reference on a P message is not an order this source ever added.
                orderId = 0;
                shares = decoder.shares();
                priceTicks = decoder.priceTicks();
                side = sideOf(decoder.buySell());
                type = EventType.HIDDEN_EXECUTION;
                return true;
            }
            case Itch50.SYSTEM_EVENT -> {
                return false;
            }
            default -> {
                return false;
            }
        }
    }

    private boolean reduce(long reference, int by, EventType eventType) {
        int slot = orders.find(reference);
        if (slot < 0) {
            unknownOrderEvents++;
            return false;
        }
        orderId = reference;
        shares = by;
        priceTicks = orders.priceAt(slot);
        side = sideOf(orders.sideAt(slot));
        type = eventType;

        orders.reduceAt(slot, by);
        if (orders.sharesAt(slot) <= 0) {
            orders.removeAt(slot);
        }
        return true;
    }

    private void emitPendingAdd() {
        orderId = pendingAddOrderRef;
        shares = pendingAddShares;
        priceTicks = pendingAddPrice;
        side = pendingAddSide;
        type = EventType.NEW_LIMIT_ORDER;
        pendingAddOrderRef = 0;
    }

    /**
     * {@code 'B'} and {@code 'S'} to the repository's {@link Side}.
     *
     * <p>Enum constants, so no allocation. And this is the one place the mapping happens, because
     * the side of an ITCH add is the side of the <em>resting</em> order -- the same convention
     * LOBSTER uses and the same one that gets misread ({@code docs/data-format.md} §6).
     */
    private static Side sideOf(byte buySell) {
        return buySell == Itch50.SIDE_BUY ? Side.BUY : Side.SELL;
    }

    @Override
    public long seq() {
        return seq;
    }

    @Override
    public long timestampNanos() {
        return timestampNanos;
    }

    @Override
    public EventType type() {
        return type;
    }

    @Override
    public long orderId() {
        return orderId;
    }

    @Override
    public int shares() {
        return shares;
    }

    @Override
    public long priceTicks() {
        return priceTicks;
    }

    @Override
    public Side side() {
        return side;
    }

    @Override
    public void close() {
        // The buffer belongs to whoever mapped it.
    }

    /** The decoder underneath, for counters and ITCH-native fields. */
    public Itch50Decoder decoder() {
        return decoder;
    }

    /** Live orders being tracked for the filtered symbols. */
    public ItchOrderIndex orders() {
        return orders;
    }

    /** Reductions naming an order this source never saw added -- pre-existing liquidity. */
    public long unknownOrderEvents() {
        return unknownOrderEvents;
    }

    /** Replace messages turned into a delete and an add. */
    public long replacesExpanded() {
        return replacesExpanded;
    }
}
