package dev.tape.engine.replay;

import dev.tape.engine.model.AlertSeverity;
import java.util.Objects;

/**
 * A surveillance event raised at a point in the session.
 *
 * <p><b>Nothing emits this yet.</b> Surveillance is phase 7. The frame exists now, encoded and
 * documented, so that adding a detector later is a change to one package rather than a protocol
 * break that every connected client has to be redeployed for -- clients written today can already
 * be told to ignore an unrecognised {@link #rule}.
 *
 * <p>What is deliberately <em>not</em> here: any structured description of what tripped. Layering
 * quote-stuffing evidence, spoofing evidence and marking-the-close evidence into one shape before a
 * single rule exists would be inventing a schema to fit rules nobody has written. {@link #summary}
 * is prose until phase 7 says otherwise.
 *
 * @param frameSeq position in this connection's frame stream.
 * @param sessionTimestampNanos the replay's position when the alert was raised.
 * @param seq seq of the message that tripped the rule, so a client can seek to it.
 * @param rule identifier of the rule that fired, e.g. {@code quote-stuffing}. Stable and
 *     machine-readable; a client may key display behaviour off it.
 * @param severity how loudly it asks to be looked at.
 * @param summary one human-readable line. Not parseable and not meant to be.
 */
public record AlertFrame(
        long frameSeq, long sessionTimestampNanos, long seq, String rule, AlertSeverity severity, String summary)
        implements Frame {

    public AlertFrame {
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(summary, "summary");
        if (rule.isBlank()) {
            throw new IllegalArgumentException("rule must not be blank");
        }
    }

    @Override
    public FrameType type() {
        return FrameType.ALERT;
    }
}
