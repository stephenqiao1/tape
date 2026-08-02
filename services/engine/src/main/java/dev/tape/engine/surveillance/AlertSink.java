package dev.tape.engine.surveillance;

/** Where a detector puts what it finds. */
@FunctionalInterface
public interface AlertSink {

    void accept(Alert alert);
}
