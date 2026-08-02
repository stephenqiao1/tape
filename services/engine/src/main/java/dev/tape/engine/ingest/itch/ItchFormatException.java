package dev.tape.engine.ingest.itch;

/**
 * The byte stream is not what ITCH 5.0 says it should be.
 *
 * <p>Unchecked, and never caught inside this package. A frame whose declared length contradicts its
 * own message type means alignment has been lost, and a decoder that recovered from that would go
 * on producing well-formed-looking values from the middle of other messages -- prices, sizes and
 * order references that are all in range and all wrong. Reconstruction from corrupt input is the
 * failure mode this repository exists to prevent, so this surfaces.
 */
public final class ItchFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ItchFormatException(String message) {
        super(message);
    }
}
