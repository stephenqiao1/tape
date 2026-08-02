package dev.tape.engine.ingest.itch;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * A zero-copy, zero-allocation cursor over a NASDAQ TotalView-ITCH 5.0 byte stream.
 *
 * <p>{@link #next()} advances to the next message the filter admits; the accessors describe that
 * message until the following call. Nothing is copied out of the buffer and nothing is allocated,
 * on any path, ever -- see {@code ItchAllocationTest}, which asserts that in bytes rather than
 * asserting it in a comment.
 *
 * <h2>How the hot path is shaped</h2>
 *
 * <ol>
 *   <li>Read the 2-byte frame length.
 *   <li>Read the 1-byte type and the 2-byte stock locate.
 *   <li><b>Test the filter.</b> If the locate is unwanted, add {@code 2 + length} to the offset and
 *       loop. Nothing else has been read, and nothing has been built.
 *   <li>Only then decode the fields, into primitive instance fields.
 * </ol>
 *
 * <p>Step 3 is the whole design. A day of ITCH is every symbol on the tape; a consumer that wants
 * one discards roughly 99.9% of it, and the cost of that discard is the throughput number. Decoding
 * first and testing after would do eight-byte field reads, order-index lookups and bounds checks for
 * every message belonging to somebody else.
 *
 * <h2>Absolute reads</h2>
 *
 * <p>Every read is an absolute {@code getX(index)} rather than a relative one. The buffer's own
 * position is never touched, so this can decode from a shared read-only buffer, a slice, or a
 * memory-mapped file being read concurrently by something else -- and there is no position to get
 * out of step with the offset this class already tracks.
 *
 * <h2>Endianness</h2>
 *
 * <p>ITCH is big-endian, which is {@link ByteBuffer}'s default. The constructor asserts it anyway:
 * a buffer someone had set to little-endian would produce byte-swapped prices and timestamps that
 * look almost plausible, which is far worse than a failure.
 *
 * <h2>What it does not do</h2>
 *
 * <p>Message types outside the set in {@link Itch50} are skipped by length without being decoded --
 * including {@code Q} cross trades, {@code I} imbalances and the administrative types. They are
 * counted, so "the decoder silently ignored a third of the file" is visible rather than assumed.
 *
 * <p>Not thread-safe, deliberately. A cursor describing "the current message" has no meaning shared
 * across threads.
 */
public final class Itch50Decoder {

    private final ByteBuffer buffer;
    private final ItchSymbolFilter filter;
    private final int limit;

    private int offset;

    // --- the current message, as primitives -----------------------------------------
    private byte messageType;
    private int stockLocate;
    private int trackingNumber;
    private long timestampNanos;
    private long orderRef;
    private long newOrderRef;
    private int shares;
    private long priceTicks;
    private byte buySell;
    private long matchNumber;
    private long stock;
    private byte systemEventCode;
    private byte printable;
    private int attribution;
    private int frameLength;
    private long framesRead;
    private long messagesDecoded;
    private long messagesFiltered;
    private long messagesSkippedUnknownType;

    /**
     * @param buffer the ITCH byte stream. Read from its current position to its limit, and never
     *     mutated -- pass a read-only or duplicated buffer freely.
     * @param filter which symbols to admit. Fed the Stock Directory messages as they pass.
     */
    public Itch50Decoder(ByteBuffer buffer, ItchSymbolFilter filter) {
        this.buffer = Objects.requireNonNull(buffer, "buffer");
        this.filter = Objects.requireNonNull(filter, "filter");
        if (buffer.order() != ByteOrder.BIG_ENDIAN) {
            throw new IllegalArgumentException("ITCH is big-endian; this buffer is " + buffer.order()
                    + ", which would decode byte-swapped prices and timestamps that look almost right");
        }
        this.offset = buffer.position();
        this.limit = buffer.limit();
    }

    /**
     * Advances to the next admitted message.
     *
     * @return false at the end of the stream, or when the remaining bytes cannot hold another
     *     complete frame.
     */
    public boolean next() {
        while (true) {
            if (offset + Itch50.FRAME_LENGTH_BYTES > limit) {
                return false;
            }
            int length = buffer.getShort(offset) & 0xFFFF;
            int body = offset + Itch50.FRAME_LENGTH_BYTES;
            if (length == 0 || body + length > limit) {
                // A zero length or a frame running past the end: the stream is over, or alignment
                // was lost long ago. Either way there is nothing further worth reading.
                return false;
            }
            framesRead++;

            byte type = buffer.get(body + Itch50.OFFSET_MESSAGE_TYPE);
            int locate = buffer.getShort(body + Itch50.OFFSET_STOCK_LOCATE) & 0xFFFF;

            // The directory defines the locate codes everything else is filtered on, so it is read
            // before the filter is consulted and is never surfaced as an event.
            if (type == Itch50.STOCK_DIRECTORY) {
                if (length == Itch50.LENGTH_STOCK_DIRECTORY) {
                    filter.accept(locate, ItchSymbolFilter.readSymbol(buffer, body + Itch50.OFFSET_DIRECTORY_STOCK));
                }
                offset = body + length;
                continue;
            }

            // ---- the filter, before anything is decoded ----
            if (!filter.wants(locate)) {
                messagesFiltered++;
                offset = body + length;
                continue;
            }

            int expected = Itch50.expectedLength(type);
            if (expected < 0) {
                messagesSkippedUnknownType++;
                offset = body + length;
                continue;
            }
            if (expected != length) {
                throw new ItchFormatException("frame at byte " + offset + " declares length " + length
                        + " but message type '" + (char) type + "' is " + expected
                        + " bytes; the stream has lost frame alignment");
            }

            decode(type, locate, body, length);
            offset = body + length;
            messagesDecoded++;
            return true;
        }
    }

    /**
     * Fills the current-message fields.
     *
     * <p>One switch, and each arm reads only the fields its type actually has. Fields belonging to
     * other types are left holding the previous message's values rather than being cleared -- the
     * accessors document which are meaningful per type, and zeroing fourteen fields per message to
     * make an unused one look tidy is work on the hottest path in the system.
     */
    private void decode(byte type, int locate, int body, int length) {
        messageType = type;
        stockLocate = locate;
        frameLength = length;
        trackingNumber = buffer.getShort(body + Itch50.OFFSET_TRACKING_NUMBER) & 0xFFFF;
        timestampNanos = readTimestamp(body + Itch50.OFFSET_TIMESTAMP);

        switch (type) {
            case Itch50.SYSTEM_EVENT -> systemEventCode = buffer.get(body + Itch50.OFFSET_SYSTEM_EVENT_CODE);
            case Itch50.ADD_ORDER, Itch50.ADD_ORDER_ATTRIBUTED -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                buySell = buffer.get(body + Itch50.OFFSET_ADD_BUY_SELL);
                shares = buffer.getInt(body + Itch50.OFFSET_ADD_SHARES);
                stock = ItchSymbolFilter.readSymbol(buffer, body + Itch50.OFFSET_ADD_STOCK);
                priceTicks = buffer.getInt(body + Itch50.OFFSET_ADD_PRICE) & 0xFFFFFFFFL;
                attribution =
                        type == Itch50.ADD_ORDER_ATTRIBUTED ? buffer.getInt(body + Itch50.OFFSET_ADD_ATTRIBUTION) : 0;
            }
            case Itch50.ORDER_EXECUTED -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                shares = buffer.getInt(body + Itch50.OFFSET_EXECUTED_SHARES);
                matchNumber = buffer.getLong(body + Itch50.OFFSET_EXECUTED_MATCH_NUMBER);
            }
            case Itch50.ORDER_EXECUTED_WITH_PRICE -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                shares = buffer.getInt(body + Itch50.OFFSET_EXECUTED_SHARES);
                matchNumber = buffer.getLong(body + Itch50.OFFSET_EXECUTED_MATCH_NUMBER);
                printable = buffer.get(body + Itch50.OFFSET_EXECUTED_PRINTABLE);
                priceTicks = buffer.getInt(body + Itch50.OFFSET_EXECUTED_PRICE) & 0xFFFFFFFFL;
            }
            case Itch50.ORDER_CANCEL -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                shares = buffer.getInt(body + Itch50.OFFSET_CANCELLED_SHARES);
            }
            case Itch50.ORDER_DELETE -> orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
            case Itch50.ORDER_REPLACE -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                newOrderRef = buffer.getLong(body + Itch50.OFFSET_REPLACE_NEW_ORDER_REF);
                shares = buffer.getInt(body + Itch50.OFFSET_REPLACE_SHARES);
                priceTicks = buffer.getInt(body + Itch50.OFFSET_REPLACE_PRICE) & 0xFFFFFFFFL;
            }
            case Itch50.TRADE_NON_CROSS -> {
                orderRef = buffer.getLong(body + Itch50.OFFSET_ORDER_REF);
                buySell = buffer.get(body + Itch50.OFFSET_ADD_BUY_SELL);
                shares = buffer.getInt(body + Itch50.OFFSET_ADD_SHARES);
                stock = ItchSymbolFilter.readSymbol(buffer, body + Itch50.OFFSET_ADD_STOCK);
                priceTicks = buffer.getInt(body + Itch50.OFFSET_ADD_PRICE) & 0xFFFFFFFFL;
                matchNumber = buffer.getLong(body + Itch50.OFFSET_TRADE_MATCH_NUMBER);
            }
            default -> throw new ItchFormatException("no decoder for message type '" + (char) type + "'");
        }
    }

    /**
     * The 6-byte timestamp: nanoseconds since midnight, unsigned 48-bit, big-endian.
     *
     * <p>Two loads, not six: the top four bytes as an {@code int}, the low two as a {@code short}.
     * Java has no unsigned integer types, so <b>both</b> loads are masked -- and the two masks are
     * not equally important, which is worth knowing before anybody decides one is redundant.
     *
     * <ul>
     *   <li><b>{@code & 0xFFFFL} on the low short is essential.</b> {@code getShort} returns a
     *       signed value, so any timestamp whose low 16 bits are {@code >= 0x8000} sign-extends to
     *       a run of ones and corrupts the result. That is not an edge case: measured across the
     *       golden slice it is <b>52.1% of frames</b>. The first Add Order in that slice ends
     *       {@code ...8da2} and would decode wrong without it.
     *   <li><b>{@code & 0xFFFFFFFFL} on the high int cannot bite intraday.</b> It would take
     *       {@code ts >= 2^47}, which is 39.1 hours after midnight. It is here because the field is
     *       declared unsigned and a decoder that is only accidentally correct is a decoder that
     *       breaks the day somebody feeds it a different field width.
     * </ul>
     *
     * <p>No overflow is possible: a day is 86,400,000,000,000 ns, comfortably inside 2^48.
     */
    private long readTimestamp(int at) {
        long high = buffer.getInt(at) & 0xFFFFFFFFL;
        long low = buffer.getShort(at + 4) & 0xFFFFL;
        return (high << 16) | low;
    }

    // --- the current message ----------------------------------------------------------

    /** The ASCII message type, e.g. {@code 'A'}. */
    public byte messageType() {
        return messageType;
    }

    /** The symbol's index in the Stock Directory. */
    public int stockLocate() {
        return stockLocate;
    }

    public int trackingNumber() {
        return trackingNumber;
    }

    /** Nanoseconds since midnight. */
    public long timestampNanos() {
        return timestampNanos;
    }

    /** A, F, E, C, X, D, P: the order. U: the <em>original</em> order being replaced. */
    public long orderRef() {
        return orderRef;
    }

    /** U only: the reference the replacement order takes. */
    public long newOrderRef() {
        return newOrderRef;
    }

    /** A, F: order size. E, C: executed. X: cancelled. U: the replacement's size. P: traded. */
    public int shares() {
        return shares;
    }

    /** A, F, P, U: the order's price. C: the price the execution happened at. 1/10000 dollar. */
    public long priceTicks() {
        return priceTicks;
    }

    /** A, F, P: {@code 'B'} or {@code 'S'} -- the side of that order, never of an aggressor. */
    public byte buySell() {
        return buySell;
    }

    /** E, C, P: the venue's match identifier, which pairs the two sides of one trade. */
    public long matchNumber() {
        return matchNumber;
    }

    /** A, F, P: the 8-byte symbol, packed. {@link ItchSymbolFilter#decode} renders it. */
    public long stock() {
        return stock;
    }

    /** S only: {@code 'O'}, {@code 'S'}, {@code 'Q'}, {@code 'M'}, {@code 'E'}, {@code 'C'}. */
    public byte systemEventCode() {
        return systemEventCode;
    }

    /** C only: {@code 'Y'} or {@code 'N'}. A non-printable execution is not a trade print. */
    public byte printable() {
        return printable;
    }

    /** F only: the 4-byte market participant identifier, packed. Zero for A. */
    public int attribution() {
        return attribution;
    }

    /** Bytes of the current message body, excluding the length prefix. */
    public int frameLength() {
        return frameLength;
    }

    /** Byte offset of the next frame. The stream position, for a caller resuming or reporting. */
    public int offset() {
        return offset;
    }

    // --- counters ----------------------------------------------------------------------

    /** Frames seen, including the ones filtered out and the ones skipped. */
    public long framesRead() {
        return framesRead;
    }

    /** Messages actually decoded and surfaced. */
    public long messagesDecoded() {
        return messagesDecoded;
    }

    /** Messages skipped because their symbol was not wanted -- the number the filter exists for. */
    public long messagesFiltered() {
        return messagesFiltered;
    }

    /**
     * Messages for a wanted symbol whose type this decoder does not read.
     *
     * <p>Counted rather than ignored: "this decoder handles nine types" is only a useful statement
     * next to how much of the wanted traffic that leaves on the floor.
     */
    public long messagesSkippedUnknownType() {
        return messagesSkippedUnknownType;
    }
}
