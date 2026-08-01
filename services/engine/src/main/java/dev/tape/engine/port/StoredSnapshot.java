package dev.tape.engine.port;

import java.util.Objects;

/**
 * A serialized book image and where in the session it belongs.
 *
 * @param seq seq of the last message applied to reach this state; the image is the book AFTER it.
 * @param timestampNanos that message's timestamp.
 * @param formatVersion encoding version of {@code image}, so a stale blob is refused rather than
 *     decoded into a plausible wrong book.
 * @param restingOrders orders in the image, carried separately as a cheap consistency check.
 * @param image the encoded {@link dev.tape.engine.book.BookImage}.
 */
public record StoredSnapshot(long seq, long timestampNanos, short formatVersion, long restingOrders, byte[] image) {

    public StoredSnapshot {
        Objects.requireNonNull(image, "image");
        if (seq < 1) {
            throw new IllegalArgumentException("seq is 1-based, got: " + seq);
        }
    }
}
