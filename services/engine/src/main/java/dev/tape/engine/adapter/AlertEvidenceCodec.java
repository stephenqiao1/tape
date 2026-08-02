package dev.tape.engine.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tape.engine.surveillance.DetectorType;
import dev.tape.engine.surveillance.Evidence;

/**
 * Evidence to and from the {@code jsonb} payload column.
 *
 * <p>Reflective on the way out -- the record's component names are the payload's keys, so the shape
 * of {@link Evidence} is the shape of the column and stays queryable in SQL without a mapping table
 * to keep in step.
 *
 * <p>Explicit on the way back, switching on the detector type the row already carries rather than
 * embedding a Jackson type id in the payload. Two reasons: the type is a column, so writing it into
 * the JSON as well would be the same fact stored twice and free to disagree; and a payload with no
 * framework metadata in it is one a human can read in {@code psql}.
 *
 * <p>Thread-safe. {@link ObjectMapper} is once configured, and nothing else is held.
 */
public final class AlertEvidenceCodec {

    private final ObjectMapper mapper = new ObjectMapper();

    public String encode(Evidence evidence) {
        try {
            return mapper.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            // Every evidence type is a record of primitives, strings and lists of the same. If one
            // fails to serialise the type is wrong, not the data, and writing a row with an empty
            // payload would leave an alert nobody can review.
            throw new StoreException(
                    "could not encode evidence for " + evidence.getClass().getSimpleName(), e);
        }
    }

    public Evidence decode(DetectorType type, String json) {
        try {
            return mapper.readValue(json, classFor(type));
        } catch (JsonProcessingException e) {
            throw new StoreException("could not decode " + type + " evidence: " + json, e);
        }
    }

    /**
     * Sealed, so a sixth detector fails to compile here rather than silently reading its evidence
     * as some other rule's.
     */
    private static Class<? extends Evidence> classFor(DetectorType type) {
        return switch (type) {
            case LAYERING -> Evidence.Layering.class;
            case SPOOFING -> Evidence.Spoofing.class;
            case QUOTE_STUFFING -> Evidence.QuoteStuffing.class;
            case MOMENTUM_IGNITION -> Evidence.MomentumIgnition.class;
            case MARKING_THE_CLOSE -> Evidence.MarkingTheClose.class;
        };
    }
}
