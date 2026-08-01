package dev.tape.engine.model;

/**
 * The seven LOBSTER message types, as defined by LOBSTER's "output structure" documentation.
 *
 * <p>The integer {@link #code()} is the value in column 2 of a LOBSTER message file. Descriptions
 * below follow LOBSTER's own wording; see {@code docs/data-format.md} for the full quotations and
 * for the parts of this that are documented but unverified against real data.
 */
public enum EventType {

    /**
     * Code 1 -- "Submission of a new limit order".
     *
     * <p>Adds {@code shares} of liquidity at {@code priceTicks} on the side given by the message's
     * {@link Side}. This is the only type that increases displayed size at a level.
     */
    NEW_LIMIT_ORDER(1),

    /**
     * Code 2 -- "Cancellation (partial deletion of a limit order)".
     *
     * <p>Removes {@code shares} from an order that <em>remains on the book</em> with its remaining
     * quantity. Contrast with {@link #DELETE}, which removes the order entirely.
     */
    PARTIAL_CANCEL(2),

    /**
     * Code 3 -- "Deletion (total deletion of a limit order)".
     *
     * <p>Removes the order completely; {@code shares} is the quantity that was still resting. In
     * this sample it is by far the most common way liquidity leaves the book.
     */
    DELETE(3),

    /**
     * Code 4 -- "Execution of a visible limit order".
     *
     * <p>A resting, displayed order traded. The message's {@link Side} is the side of that
     * <em>resting</em> order, so the aggressor traded in the opposite direction -- see {@link Side}
     * and {@code docs/data-format.md} §6.
     */
    VISIBLE_EXECUTION(4),

    /**
     * Code 5 -- "Execution of a hidden limit order".
     *
     * <p>A non-displayed order traded. Hidden orders carry no public reference number: every
     * type-5 row in the AAPL 2012-06-21 sample has {@code orderId == 0}, and no other type ever
     * does. That sentinel is <em>not</em> stated in LOBSTER's documentation -- it is an observed
     * regularity, recorded in {@code docs/data-format.md} §9.
     */
    HIDDEN_EXECUTION(5),

    /**
     * Code 6 -- "Indicates a cross trade, e.g. auction trade".
     *
     * <p>Does not occur in the AAPL 2012-06-21 sample. LOBSTER documents nothing about what the
     * remaining columns mean for a cross trade, so the meaning of order id and side here is
     * unknown. Do not assume.
     */
    CROSS_TRADE(6),

    /**
     * Code 7 -- "Trading halt indicator".
     *
     * <p>Does not occur in the AAPL 2012-06-21 sample. For this type the price column is <b>not a
     * price</b> but a sub-code: {@code -1} halted, {@code 0} quoting resumed, {@code 1} trading
     * resumed. Order id and shares are {@code 0} and the direction is always {@code -1} and carries
     * no side information. The book is unchanged across a halt message. See
     * {@code docs/data-format.md} §3.
     */
    TRADING_HALT(7);

    private final int code;

    EventType(int code) {
        this.code = code;
    }

    /** The integer in column 2 of a LOBSTER message file. */
    public int code() {
        return code;
    }

    /**
     * Maps a LOBSTER type code to its constant.
     *
     * @throws IllegalArgumentException if {@code code} is not one of the seven documented types. An
     *     unknown code means the file is not what we think it is, so it is an error rather than a
     *     value to skip.
     */
    public static EventType ofCode(int code) {
        return switch (code) {
            case 1 -> NEW_LIMIT_ORDER;
            case 2 -> PARTIAL_CANCEL;
            case 3 -> DELETE;
            case 4 -> VISIBLE_EXECUTION;
            case 5 -> HIDDEN_EXECUTION;
            case 6 -> CROSS_TRADE;
            case 7 -> TRADING_HALT;
            default -> throw new IllegalArgumentException("unknown LOBSTER event type code: " + code);
        };
    }
}
