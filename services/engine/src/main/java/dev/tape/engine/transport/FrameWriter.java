package dev.tape.engine.transport;

import dev.tape.engine.replay.Frame;
import java.io.IOException;

/**
 * Writes one frame to a transport, blocking if it must.
 *
 * <p>The whole of what {@link BufferedFrameSink} needs to know about WebSockets, which is why
 * neither it nor its test has ever seen one. Called from exactly one thread per sink, so an
 * implementation over a connection that forbids concurrent sends -- as a WebSocket session does --
 * needs no locking.
 */
@FunctionalInterface
public interface FrameWriter {

    /** Encodes and sends a frame. May block until the transport accepts it. */
    void write(Frame frame) throws IOException;
}
