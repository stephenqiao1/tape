package dev.tape.engine.model;

/**
 * The deepest visible level of a windowed extract, on both sides.
 *
 * <p>A level-N feed cannot describe its own edge: liquidity enters and leaves level N from depth
 * the messages never mention. 5,423 of the AAPL sample's 400,391 messages are unapplicable without
 * this. See {@code docs/data-format.md} §10 -- this record exists solely because that is true.
 *
 * @param askPriceTicks price of the deepest visible ask.
 * @param askShares total shares there.
 * @param bidPriceTicks price of the deepest visible bid.
 * @param bidShares total shares there.
 */
public record WindowEdge(long askPriceTicks, long askShares, long bidPriceTicks, long bidShares) {

    public WindowEdge {
        if (askShares < 0 || bidShares < 0) {
            throw new IllegalArgumentException("edge shares must not be negative");
        }
    }
}
