package dev.tape.engine.replay;

import java.util.List;

/**
 * The executions that happened in this window, in seq order. The tape.
 *
 * <p>Separate from {@link DeltaFrame} because prints and levels answer different questions and a
 * client usually renders them in different widgets. Hidden executions appear here and nowhere else:
 * they trade real shares but move no visible level.
 *
 * <p>Unlike levels, prints cannot be coalesced -- two trades at one price are two facts, not one
 * superseding the other. So this frame is capped instead. Past the cap the <em>most recent</em>
 * prints are kept, because a scrolling tape shows the present, and {@link #omitted} says exactly
 * how many were left out. It is never silently truncated: a client that needs every print at 1000x
 * should be reading the database, not a viewer socket.
 *
 * @param frameSeq position in this connection's frame stream.
 * @param sessionTimestampNanos the replay's position, nanoseconds after midnight.
 * @param trades the prints, oldest first. Never empty -- a window with no trades sends no frame.
 * @param omitted prints dropped to honour the per-frame cap. {@code 0} normally.
 */
public record TradesFrame(long frameSeq, long sessionTimestampNanos, List<TradePrint> trades, int omitted)
        implements Frame {

    public TradesFrame {
        trades = List.copyOf(trades);
        if (trades.isEmpty()) {
            throw new IllegalArgumentException("a trades frame with no prints should not be sent at all");
        }
        if (omitted < 0) {
            throw new IllegalArgumentException("omitted must not be negative, got: " + omitted);
        }
    }

    @Override
    public FrameType type() {
        return FrameType.TRADES;
    }
}
