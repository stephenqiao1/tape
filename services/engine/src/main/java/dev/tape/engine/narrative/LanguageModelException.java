package dev.tape.engine.narrative;

/**
 * A provider could not be asked, or could not be understood.
 *
 * <p>Unchecked, and caught in exactly one place: {@link NarrativeService}, which turns it into a
 * narrative whose status is {@link NarrativeStatus#UNAVAILABLE} and whose detail is
 * {@link #getMessage()}. That is the only swallowed exception in this package, and it is swallowed
 * on purpose -- a narrative is an embellishment on a finding, and an unreachable vendor must not
 * stop a reviewer seeing the alert and its evidence.
 *
 * <p>Contrast {@code dev.tape.engine.adapter.StoreException}, which is never caught: a failed book
 * write is data corruption. A failed narrative is a missing sentence.
 *
 * <p>The message reaches the viewer, so it should say what went wrong without saying what the API
 * key is.
 */
public final class LanguageModelException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LanguageModelException(String message) {
        super(message);
    }

    public LanguageModelException(String message, Throwable cause) {
        super(message, cause);
    }
}
