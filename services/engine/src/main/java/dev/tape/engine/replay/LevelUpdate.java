package dev.tape.engine.replay;

import dev.tape.engine.model.Side;
import java.util.Objects;

/**
 * One price level's new displayed size, as seen through a top-N window.
 *
 * <p>Absolute, not incremental. A client sets the level to {@code shares} rather than adding to it,
 * so a delta applied twice leaves the same book as a delta applied once -- which matters because a
 * client that reconnects mid-stream cannot know what it already applied.
 *
 * @param side which side of the book moved.
 * @param priceTicks the price, in 1/10000 of a dollar.
 * @param shares total displayed shares now at that price, or {@code 0} meaning "this price is no
 *     longer in your view". Zero does <em>not</em> necessarily mean the level was emptied: a level
 *     pushed out of the top N by better prices arriving also leaves the window. Both readings are
 *     the same for a client that only holds N levels, which is the only client this frame is for.
 */
public record LevelUpdate(Side side, long priceTicks, long shares) {

    public LevelUpdate {
        Objects.requireNonNull(side, "side");
        if (shares < 0) {
            throw new IllegalArgumentException("shares must not be negative, got: " + shares);
        }
    }
}
