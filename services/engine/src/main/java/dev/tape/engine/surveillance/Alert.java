package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import java.util.Objects;

/**
 * One detector finding: a claim about a span of the session.
 *
 * <p>A span, not a point. Manipulation patterns are sequences -- a stack, a trade, an unstack --
 * and an alert that named only the message which completed the sequence would send a reviewer to
 * the end of the story. The range is what lets the viewer seek to the beginning and watch it
 * happen.
 *
 * @param type which rule fired.
 * @param severity how loudly it asks to be looked at.
 * @param seqStart first message of the implicated activity.
 * @param seqEnd last message of it. Equal to {@code seqStart} for a single-message finding.
 * @param timestampStartNanos when that activity began, nanoseconds after midnight.
 * @param timestampEndNanos when it ended.
 * @param summary one human-readable line. Not parseable and not meant to be -- everything a
 *     machine should read is in {@link #evidence()}.
 * @param evidence the specific orders and numbers the rule used.
 */
public record Alert(
        DetectorType type,
        AlertSeverity severity,
        long seqStart,
        long seqEnd,
        long timestampStartNanos,
        long timestampEndNanos,
        String summary,
        Evidence evidence) {

    public Alert {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(evidence, "evidence");
        if (seqStart < 1) {
            throw new IllegalArgumentException("seq is 1-based, got: " + seqStart);
        }
        if (seqEnd < seqStart) {
            throw new IllegalArgumentException("seqEnd " + seqEnd + " is before seqStart " + seqStart);
        }
        if (timestampStartNanos < 0) {
            throw new IllegalArgumentException("timestampStartNanos must not be negative");
        }
        if (timestampEndNanos < timestampStartNanos) {
            throw new IllegalArgumentException(
                    "timestampEndNanos " + timestampEndNanos + " is before " + timestampStartNanos);
        }
    }

    /** How many messages the implicated activity spans, inclusive. */
    public long seqSpan() {
        return seqEnd - seqStart + 1;
    }

    /** How long it took, in nanoseconds of session time. */
    public long durationNanos() {
        return timestampEndNanos - timestampStartNanos;
    }
}
