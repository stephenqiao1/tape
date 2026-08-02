package dev.tape.engine.api;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.port.StoredAlert;
import dev.tape.engine.surveillance.Evidence;

/**
 * One alert as the viewer sees it.
 *
 * <p>A DTO rather than the domain record because the wire shape is a contract and
 * {@link dev.tape.engine.surveillance.Alert} is not -- the detectors should be free to gain a field
 * without that being a client break. The evidence is passed through as-is: it is already a plain
 * record of numbers, and re-shaping it here would mean a second description of every rule's output.
 *
 * @param id addresses one alert.
 * @param detector kebab-case rule name, matching {@code docs/detectors/<name>.md}.
 * @param severity how loudly it asks to be looked at.
 * @param seqStart first message of the implicated activity.
 * @param seqEnd last message of it.
 * @param timestampStartNanos when the pattern began. <b>This is what a viewer seeks to</b> -- the
 *     end of a pattern is the end of the story.
 * @param timestampEndNanos when it ended.
 * @param summary one human-readable line.
 * @param evidence the specific orders and numbers the rule compared.
 * @param narrative the generated explanation, or {@code null} when no narration run has looked at
 *     this alert. Omitted from the JSON entirely in that case ({@code non_null} inclusion), which
 *     is the shape the viewer treats as "not attempted" -- distinct from a narrative whose status
 *     is {@code UNAVAILABLE}, which means one was attempted and there is a reason. Everything
 *     above this field was computed by a deterministic rule and does not depend on it.
 */
public record AlertView(
        long id,
        String detector,
        AlertSeverity severity,
        long seqStart,
        long seqEnd,
        long timestampStartNanos,
        long timestampEndNanos,
        String summary,
        Evidence evidence,
        NarrativeView narrative) {

    public static AlertView of(StoredAlert stored, NarrativeView narrative) {
        return new AlertView(
                stored.id(),
                stored.alert().type().wireName(),
                stored.alert().severity(),
                stored.alert().seqStart(),
                stored.alert().seqEnd(),
                stored.alert().timestampStartNanos(),
                stored.alert().timestampEndNanos(),
                stored.alert().summary(),
                stored.alert().evidence(),
                narrative);
    }
}
