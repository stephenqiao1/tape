package dev.tape.engine.model;

/**
 * The side of the <em>resting limit order</em> an event happened to.
 *
 * <p>This is the single most misread field in LOBSTER data, so, precisely: side never describes the
 * aggressor. LOBSTER's own note reads
 *
 * <blockquote>
 *
 * "Execution of a sell (buy) limit order corresponds to a buyer (seller) initiated trade, i.e. buy
 * (sell) trade."
 *
 * </blockquote>
 *
 * <p>So on an execution, the trade's aggressor traded in the <em>opposite</em> direction to this
 * value. Code that wants signed trade flow must negate it. See {@code docs/data-format.md} §6.
 */
public enum Side {

    /** LOBSTER direction {@code 1}: a buy limit order, resting on the bid. */
    BUY(1),

    /** LOBSTER direction {@code -1}: a sell limit order, resting on the ask. */
    SELL(-1);

    private final int direction;

    Side(int direction) {
        this.direction = direction;
    }

    /** The integer in column 6 of a LOBSTER message file. */
    public int direction() {
        return direction;
    }

    /**
     * Maps a LOBSTER direction to its constant.
     *
     * <p>Note that for {@link EventType#TRADING_HALT} LOBSTER always writes {@code -1} as filler,
     * which maps to {@link #SELL} but means nothing. This method has no way to know that; callers
     * must not read a side off a halt message.
     *
     * @throws IllegalArgumentException if {@code direction} is anything other than ±1.
     */
    public static Side ofDirection(int direction) {
        return switch (direction) {
            case 1 -> BUY;
            case -1 -> SELL;
            default -> throw new IllegalArgumentException("unknown LOBSTER direction (expected 1 or -1): " + direction);
        };
    }
}
