package dev.tape.engine.ingest;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;

/**
 * A stream of market data events, read one at a time without allocating one.
 *
 * <h2>Why this is a cursor and not an {@code Iterator}</h2>
 *
 * <p>An {@code Iterator<MarketMessage>} has to mint an object per event. On a full ITCH day that is
 * roughly 250 million objects for one symbol's worth of interest, almost all of them dead before
 * the next message is read, and the allocation is not the whole cost -- it is the card marking, the
 * eventual copy out of eden, and the cache line the next message no longer occupies.
 *
 * <p>So the contract here is the flyweight one: {@link #next()} advances to the next event and the
 * accessors describe <em>that</em> event until the following call. Nothing is allocated, and the
 * caller reads primitives.
 *
 * <p>The cost is that a value read from here is not a value that can be kept. {@link #materialise()}
 * exists for the callers that genuinely need an object -- ingest builds one per row on its way into
 * a COPY stream, and one allocation per row is irrelevant next to a database round trip.
 *
 * <h2>Fields that do not apply</h2>
 *
 * <p>Not every source carries every field, and not every event has every field. Accessors document
 * their own "not applicable" value rather than throwing: a parser that threw on
 * {@link #orderId()} for a trade message would push a type switch into every caller, and the
 * sentinel is already the vendor's own convention in both formats ({@code docs/data-format.md} §9.3
 * records LOBSTER's use of {@code 0} for exactly this).
 *
 * <h2>Threading</h2>
 *
 * <p>Single-reader. A cursor whose accessors describe "the current message" has no meaning shared
 * across threads, and guarding it would cost more than the allocation it exists to avoid.
 */
public interface MessageSource extends AutoCloseable {

    /**
     * Advances to the next event this source will report.
     *
     * <p>Events the source filters out -- a symbol nobody asked for, a message type the book does
     * not care about -- are consumed inside this call and never surface. That is the difference
     * between filtering and skipping: a caller that had to test and discard would already have
     * paid for the message it did not want.
     *
     * @return false when the stream is exhausted. Never blocks.
     */
    boolean next();

    /**
     * Position of the current event in its source, 1-based.
     *
     * <p>File order, not a feed sequence number. Neither format carries one that survives
     * filtering: LOBSTER strips the messages that do not affect the book
     * ({@code docs/data-format.md} §9.8), and an ITCH stream that has been filtered to one symbol
     * is not consecutive either.
     */
    long seq();

    /** Nanoseconds after midnight. Not an absolute instant; see {@code docs/data-format.md} §4. */
    long timestampNanos();

    /** What happened. */
    EventType type();

    /**
     * The venue's order reference.
     *
     * <p>{@code 0} where the event names no order -- a hidden execution, a halt, a non-displayable
     * trade. Never a real order id in either format.
     */
    long orderId();

    /** Shares. {@code 0} where the event has no size. */
    int shares();

    /**
     * Price in units of 1/10000 of a dollar, so {@code 5853300} is $585.33.
     *
     * <p>The two formats agree on this unit exactly: LOBSTER documents "dollar price times 10000"
     * and ITCH 5.0 prices are 4-byte integers with four implied decimal places. No conversion, and
     * no float anywhere -- {@code AGENTS.md} §4.
     *
     * <p>Signed, because LOBSTER overloads this column with a halt sub-code of {@code -1}.
     */
    long priceTicks();

    /**
     * The side of the <em>resting</em> order, never the aggressor's.
     *
     * <p>The single most misread field in this data ({@code docs/data-format.md} §6). Both formats
     * express it this way, so both sources report it this way, and code that wants signed trade
     * flow negates it on an execution -- in one place, at the consumer.
     */
    Side side();

    /**
     * The current event as an object.
     *
     * <p>The one allocating call, named so that it is obvious at the call site. Everything on the
     * hot path uses the accessors.
     */
    default MarketMessage materialise() {
        return new MarketMessage(seq(), timestampNanos(), type(), orderId(), shares(), priceTicks(), side());
    }

    @Override
    void close();
}
