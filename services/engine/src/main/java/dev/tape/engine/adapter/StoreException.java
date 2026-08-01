package dev.tape.engine.adapter;

/**
 * A store could not do what it was asked.
 *
 * <p>Unchecked so it travels out of streams and lambdas, and never caught inside the adapters. A
 * store that half-worked is worse than one that failed: partial data reconstructs into a wrong
 * book, and a wrong book is the failure mode this repository exists to prevent.
 */
public final class StoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    StoreException(String message, Throwable cause) {
        super(message, cause);
    }

    StoreException(String message) {
        super(message);
    }
}
