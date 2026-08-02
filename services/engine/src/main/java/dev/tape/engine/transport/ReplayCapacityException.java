package dev.tape.engine.transport;

/**
 * Thrown when the process already has as many replays open as it is configured to run.
 *
 * <p>Every replay costs a scheduled task, a frame queue and a book. Refusing the next one is how
 * that stays a bounded cost; accepting it and hoping is how a viewer service falls over during the
 * one session everybody wants to watch.
 */
public final class ReplayCapacityException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public ReplayCapacityException(String message) {
        super(message);
    }
}
