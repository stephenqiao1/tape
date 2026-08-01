package dev.tape.engine.book;

/**
 * One aggregate price level: a price and the total displayed shares resting at it.
 *
 * @param priceTicks price in units of 1/10000 of a dollar (see {@code docs/data-format.md} §5).
 * @param shares total displayed size at that price. Always positive in a snapshot -- a level with
 *     no volume is removed from the book rather than kept as an empty shell.
 */
public record BookLevel(long priceTicks, long shares) {

    public BookLevel {
        if (shares < 0) {
            throw new IllegalArgumentException("shares must not be negative, got: " + shares);
        }
    }
}
