package dev.tape.engine.book;

/**
 * Thrown when the book is asked to do something that cannot be reconciled with the data it already
 * holds -- a reduction larger than the resting size, a reduction at a price with nothing on it, a
 * state that would leave the book crossed.
 *
 * <p>Unchecked, and never caught inside the core. In reconstruction a wrong book is worse than no
 * book: if the stream and the state disagree, something upstream is broken and the caller has to
 * know. This is the type that says so.
 */
public final class BookIntegrityException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    BookIntegrityException(String message) {
        super(message);
    }
}
