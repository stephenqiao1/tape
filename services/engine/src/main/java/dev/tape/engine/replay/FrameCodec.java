package dev.tape.engine.replay;

/**
 * Turns a {@link Frame} into bytes for the wire.
 *
 * <p>The seam for replacing JSON with a binary encoding. Everything upstream of here -- the
 * session, the coalescing, the backpressure policy -- deals in {@link Frame} values and has no
 * opinion about their representation; everything downstream is a socket write. Swapping the
 * encoding is one bean and one property.
 *
 * <p>{@link #name()} rides in the connection handshake precisely so that swap does not have to be
 * silent: a client is told which encoding it is about to read rather than guessing from the first
 * byte.
 *
 * <p>Implementations must be thread-safe. One codec is shared by every connection.
 */
public interface FrameCodec {

    /** Codec identifier, reported to the client on connect. {@code json} today. */
    String name();

    /**
     * Whether frames go out as WebSocket <em>text</em> messages. A binary codec answers false and
     * the same bytes are sent as a binary message instead.
     */
    boolean isText();

    /** Encodes one frame. Never returns null. */
    byte[] encode(Frame frame);
}
