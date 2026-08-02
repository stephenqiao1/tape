package dev.tape.engine.ingest.itch;

/**
 * The NASDAQ TotalView-ITCH 5.0 wire format, in one place.
 *
 * <p>Every offset and length used by the decoder is named here rather than written inline, because
 * a magic {@code 19} in a decoder is a number nobody can check and a whole class of silent
 * corruption: an off-by-one in a field offset produces plausible-looking values, not an exception.
 *
 * <h2>Framing</h2>
 *
 * <p>The file format is a flat sequence of frames, each a <b>2-byte big-endian length</b> followed
 * by that many bytes of message body. There is no framing header, no checksum and no separator --
 * the length prefix is the only structure, so a decoder that loses alignment stays lost.
 *
 * <p>Everything is big-endian, and all integers are unsigned.
 *
 * <h2>The common header</h2>
 *
 * <p>Every message body starts the same way:
 *
 * <pre>
 *   offset  size  field
 *        0     1  message type      an ASCII letter
 *        1     2  stock locate      the symbol's index in the Stock Directory
 *        3     2  tracking number   NASDAQ internal
 *        5     6  timestamp         nanoseconds since midnight, unsigned 48-bit
 *       11     -  body
 * </pre>
 *
 * <p>The <b>stock locate</b> at offset 1 is the reason a symbol filter can be cheap: it is present
 * on every message type, including the ones that carry no symbol at all, so filtering is a
 * two-byte read and an array lookup rather than an eight-byte comparison that half the message
 * types could not support anyway. See {@link ItchSymbolFilter}.
 *
 * <h2>The message types this decoder handles</h2>
 *
 * <pre>
 *   S  12  system event      eventCode(11,1)
 *   R  39  stock directory   stock(11,8) -- read only to build the locate table
 *   A  36  add order         orderRef(11,8) buySell(19,1) shares(20,4) stock(24,8) price(32,4)
 *   F  40  add w/ attribution   ... as A, plus attribution(36,4)
 *   E  31  execute           orderRef(11,8) executedShares(19,4) matchNumber(23,8)
 *   C  36  execute w/ price  ... as E, plus printable(31,1) executionPrice(32,4)
 *   X  23  cancel            orderRef(11,8) cancelledShares(19,4)
 *   D  19  delete            orderRef(11,8)
 *   U  35  replace           originalRef(11,8) newRef(19,8) shares(27,4) price(31,4)
 *   P  44  trade (non-cross) orderRef(11,8) buySell(19,1) shares(20,4) stock(24,8) price(32,4)
 *                            matchNumber(36,8)
 * </pre>
 *
 * <p>The lengths above were <b>confirmed against the real feed</b> rather than taken on trust: a
 * histogram over 25,740,641 frames of the 2019-12-30 sample reports exactly one length per type,
 * and each matches the field layout summed here. Anything else would have meant a mis-read
 * specification, and it is far cheaper to discover that from a histogram than from a book that
 * drifts.
 *
 * <h2>Prices</h2>
 *
 * <p>4-byte unsigned with four implied decimal places, so {@code 5853300} is $585.33 -- the same
 * unit LOBSTER documents as "dollar price times 10000" ({@code docs/data-format.md} §5). The two
 * formats agree exactly, so nothing converts and nothing rounds.
 *
 * <p>Read as a {@code long}, not an {@code int}: the field is unsigned 32-bit, so a price above
 * $214,748.36 does not fit a signed {@code int}. Rare, but Berkshire Hathaway A trades above
 * $400,000, and the failure mode of getting it wrong is a negative price rather than an exception.
 */
public final class Itch50 {

    private Itch50() {}

    // --- framing ---------------------------------------------------------------------

    /** Bytes of big-endian length prefix in front of every message body. */
    public static final int FRAME_LENGTH_BYTES = 2;

    // --- the common header -----------------------------------------------------------

    public static final int OFFSET_MESSAGE_TYPE = 0;
    public static final int OFFSET_STOCK_LOCATE = 1;
    public static final int OFFSET_TRACKING_NUMBER = 3;
    public static final int OFFSET_TIMESTAMP = 5;

    /** Bytes of timestamp. Six, not eight -- see {@code Itch50Decoder#timestampNanos}. */
    public static final int TIMESTAMP_BYTES = 6;

    /** Where every message's own fields begin. */
    public static final int OFFSET_BODY = 11;

    // --- message type codes ----------------------------------------------------------

    public static final byte SYSTEM_EVENT = 'S';
    public static final byte STOCK_DIRECTORY = 'R';
    public static final byte ADD_ORDER = 'A';
    public static final byte ADD_ORDER_ATTRIBUTED = 'F';
    public static final byte ORDER_EXECUTED = 'E';
    public static final byte ORDER_EXECUTED_WITH_PRICE = 'C';
    public static final byte ORDER_CANCEL = 'X';
    public static final byte ORDER_DELETE = 'D';
    public static final byte ORDER_REPLACE = 'U';
    public static final byte TRADE_NON_CROSS = 'P';

    // --- message lengths, for validating the frame we were handed --------------------

    public static final int LENGTH_SYSTEM_EVENT = 12;
    public static final int LENGTH_STOCK_DIRECTORY = 39;
    public static final int LENGTH_ADD_ORDER = 36;
    public static final int LENGTH_ADD_ORDER_ATTRIBUTED = 40;
    public static final int LENGTH_ORDER_EXECUTED = 31;
    public static final int LENGTH_ORDER_EXECUTED_WITH_PRICE = 36;
    public static final int LENGTH_ORDER_CANCEL = 23;
    public static final int LENGTH_ORDER_DELETE = 19;
    public static final int LENGTH_ORDER_REPLACE = 35;
    public static final int LENGTH_TRADE_NON_CROSS = 44;

    // --- field offsets, relative to the start of the message body --------------------

    /** S: 'O' start of messages, 'S' start of system hours, 'Q' start of market hours, and so on. */
    public static final int OFFSET_SYSTEM_EVENT_CODE = 11;

    /** R: the 8-byte symbol whose locate this message defines. */
    public static final int OFFSET_DIRECTORY_STOCK = 11;

    /** A, F, E, C, X, D, P: the order this message is about. U calls it the *original* reference. */
    public static final int OFFSET_ORDER_REF = 11;

    /** A, F, P: 'B' or 'S', the side of the order being added -- not of any aggressor. */
    public static final int OFFSET_ADD_BUY_SELL = 19;

    public static final int OFFSET_ADD_SHARES = 20;
    public static final int OFFSET_ADD_STOCK = 24;
    public static final int OFFSET_ADD_PRICE = 32;

    /** F only: the 4-byte market participant identifier. */
    public static final int OFFSET_ADD_ATTRIBUTION = 36;

    /** E, C. */
    public static final int OFFSET_EXECUTED_SHARES = 19;

    public static final int OFFSET_EXECUTED_MATCH_NUMBER = 23;

    /** C only: 'Y' or 'N'. A non-printable execution must not be counted as a trade print. */
    public static final int OFFSET_EXECUTED_PRINTABLE = 31;

    /** C only: the price this execution actually happened at, which is not the order's price. */
    public static final int OFFSET_EXECUTED_PRICE = 32;

    /** X. */
    public static final int OFFSET_CANCELLED_SHARES = 19;

    /** U. */
    public static final int OFFSET_REPLACE_NEW_ORDER_REF = 19;

    public static final int OFFSET_REPLACE_SHARES = 27;
    public static final int OFFSET_REPLACE_PRICE = 31;

    /** P. */
    public static final int OFFSET_TRADE_MATCH_NUMBER = 36;

    // --- field encodings --------------------------------------------------------------

    /** Symbols are 8 bytes of ASCII, right-padded with spaces. */
    public static final int STOCK_BYTES = 8;

    public static final byte SIDE_BUY = 'B';
    public static final byte SIDE_SELL = 'S';

    /** Locate codes are unsigned 16-bit, so this many of them can exist. */
    public static final int LOCATE_COUNT = 1 << 16;

    /**
     * The expected body length for a type, or {@code -1} for a type this decoder does not read.
     *
     * <p>Used to reject a frame whose length disagrees with its type. That check is worth its cost:
     * the only structure in the file is the length prefix, so a decoder that has lost alignment
     * will keep producing well-formed-looking garbage forever, and a length that contradicts its
     * own type is the first place that becomes detectable.
     */
    public static int expectedLength(byte messageType) {
        return switch (messageType) {
            case SYSTEM_EVENT -> LENGTH_SYSTEM_EVENT;
            case STOCK_DIRECTORY -> LENGTH_STOCK_DIRECTORY;
            case ADD_ORDER -> LENGTH_ADD_ORDER;
            case ADD_ORDER_ATTRIBUTED -> LENGTH_ADD_ORDER_ATTRIBUTED;
            case ORDER_EXECUTED -> LENGTH_ORDER_EXECUTED;
            case ORDER_EXECUTED_WITH_PRICE -> LENGTH_ORDER_EXECUTED_WITH_PRICE;
            case ORDER_CANCEL -> LENGTH_ORDER_CANCEL;
            case ORDER_DELETE -> LENGTH_ORDER_DELETE;
            case ORDER_REPLACE -> LENGTH_ORDER_REPLACE;
            case TRADE_NON_CROSS -> LENGTH_TRADE_NON_CROSS;
            default -> -1;
        };
    }
}
