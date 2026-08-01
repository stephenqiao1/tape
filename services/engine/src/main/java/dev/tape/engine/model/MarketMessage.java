package dev.tape.engine.model;

import java.util.Objects;

/**
 * One normalised market data event: a single row of a LOBSTER message file, with its units made
 * explicit and its floating-point representation removed.
 *
 * <p>Everything here is an integer. LOBSTER's decimal seconds are converted to nanoseconds at parse
 * time and its 1/10000-dollar prices are kept as integer ticks, so nothing downstream ever handles
 * a {@code double} or a {@code BigDecimal}. See {@code AGENTS.md} §4.
 *
 * @param seq 1-based position of this message in its source file. LOBSTER files carry <b>no</b>
 *     sequence number -- the vendor strips the ITCH messages that do not affect the book, so
 *     consecutive rows are not consecutive feed events and no gap is detectable. This value is
 *     therefore synthesised by the reader from file order and is meaningful only within one file.
 * @param timestampNanos nanoseconds after midnight, exact. LOBSTER writes seconds after midnight
 *     with a variable number of decimal places (trailing zeros are stripped), which the reader
 *     right-pads to nine digits before scaling. The time zone of that midnight is not stated by
 *     LOBSTER; see {@code docs/data-format.md} §4. This is deliberately not an absolute instant.
 * @param type what happened; see {@link EventType}.
 * @param orderId LOBSTER's "unique order reference number". {@code 0} is a sentinel used for hidden
 *     executions ({@link EventType#HIDDEN_EXECUTION}) and for {@link EventType#TRADING_HALT}; it is
 *     never a real order.
 * @param shares number of shares. {@code 0} for {@link EventType#TRADING_HALT}.
 * @param priceTicks price in units of 1/10000 of a dollar, so {@code 5853300} is $585.33. For
 *     {@link EventType#TRADING_HALT} this column is <b>not a price</b> but a halt sub-code of
 *     {@code -1}, {@code 0} or {@code 1}, which is why the type is signed and unvalidated here.
 * @param side side of the <em>resting</em> order; see {@link Side}. Meaningless for {@link
 *     EventType#TRADING_HALT}, where LOBSTER writes {@code -1} as filler.
 */
public record MarketMessage(
        long seq, long timestampNanos, EventType type, long orderId, int shares, long priceTicks, Side side) {

    /**
     * Validates only what holds for <em>every</em> event type.
     *
     * <p>Deliberately weak: price is unconstrained because halts overload it with a negative
     * sub-code, and {@code orderId} and {@code shares} may legitimately be zero. Type-specific
     * invariants belong to whatever consumes the message, not here.
     */
    public MarketMessage {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(side, "side");
        if (seq < 1) {
            throw new IllegalArgumentException("seq is 1-based, got: " + seq);
        }
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must not be negative, got: " + timestampNanos);
        }
        if (shares < 0) {
            throw new IllegalArgumentException("shares must not be negative, got: " + shares);
        }
        if (orderId < 0) {
            throw new IllegalArgumentException("orderId must not be negative, got: " + orderId);
        }
    }
}
