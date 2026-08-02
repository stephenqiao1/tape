package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * The only thing this package can produce.
 *
 * <p>Text and the telemetry of getting it. Note what is <em>not</em> here: no alert, no severity,
 * no decision, no flag a caller could read as "suppress this". That absence is the architectural
 * constraint, expressed in the one place a compiler can enforce it. A prompt can drift; a return
 * type cannot.
 *
 * @param status generated, reused, or unavailable.
 * @param text the explanation. Empty when {@code status} is {@link NarrativeStatus#UNAVAILABLE},
 *     and non-blank otherwise.
 * @param detail why there is no text. Empty unless {@code status} is
 *     {@link NarrativeStatus#UNAVAILABLE}. Reaches the viewer, so it says what went wrong without
 *     saying what the credential was.
 * @param evidenceHash the digest of the prompt this narrative belongs to -- see
 *     {@link EvidenceDigest}. Stored so a later run can tell "the same alert, already explained"
 *     from "an alert whose evidence changed because a threshold moved".
 * @param cost what it cost and what answered. Always present, including for a narrative that never
 *     reached a provider, because the routing decision is worth recording even when the call was
 *     not made.
 */
public record Narrative(NarrativeStatus status, String text, String detail, String evidenceHash, NarrativeCost cost) {

    public Narrative {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(detail, "detail");
        Objects.requireNonNull(evidenceHash, "evidenceHash");
        Objects.requireNonNull(cost, "cost");
        if (status == NarrativeStatus.UNAVAILABLE) {
            if (!text.isEmpty()) {
                throw new IllegalArgumentException("an unavailable narrative must carry no text");
            }
            if (detail.isBlank()) {
                throw new IllegalArgumentException("an unavailable narrative must say why");
            }
        } else if (text.isBlank()) {
            throw new IllegalArgumentException(status + " narrative must carry text");
        }
        boolean shouldBeBilled = status == NarrativeStatus.GENERATED;
        if (shouldBeBilled != cost.billed()) {
            throw new IllegalArgumentException("exactly the generated narratives are billed; " + status + " was "
                    + (cost.billed() ? "billed" : "not billed"));
        }
    }

    public static Narrative generated(String text, String evidenceHash, NarrativeCost cost) {
        return new Narrative(NarrativeStatus.GENERATED, text, "", evidenceHash, cost);
    }

    /** The same text, re-served. The original's telemetry rides along, marked unbilled. */
    public Narrative asCacheHit() {
        return new Narrative(NarrativeStatus.CACHED, text, "", evidenceHash, cost.asCacheHit());
    }

    public static Narrative unavailable(String evidenceHash, RoutingDecision decision, String detail) {
        return new Narrative(NarrativeStatus.UNAVAILABLE, "", detail, evidenceHash, NarrativeCost.notCalled(decision));
    }
}
