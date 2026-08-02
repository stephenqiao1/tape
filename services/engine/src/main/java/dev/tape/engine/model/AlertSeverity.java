package dev.tape.engine.model;

/**
 * How loudly a surveillance alert asks to be looked at.
 *
 * <p>Three levels, because a scale finer than that is a scale nobody calibrates. Shared by the
 * detectors that raise it and the wire frame that carries it, so the two cannot drift apart.
 */
public enum AlertSeverity {

    /** Worth recording, not worth interrupting anyone for. */
    INFO,

    /** Anomalous. A human should look at it before the end of the session. */
    WARNING,

    /** Believed to be a real event of the kind the rule exists to catch. */
    CRITICAL
}
