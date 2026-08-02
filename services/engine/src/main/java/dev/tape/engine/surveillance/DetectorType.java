package dev.tape.engine.surveillance;

/**
 * The five rules.
 *
 * <p>The constant name is what goes in {@code market.alerts.detector_type}; {@link #wireName()} is
 * the kebab-case identifier an ALERT frame carries as its {@code rule}. Both are stable: renaming
 * one is a schema change and a protocol break at the same time.
 */
public enum DetectorType {

    /** Stacked one-sided orders, an opposite-side trade, then mass cancellation. */
    LAYERING("layering"),

    /** A large order near the touch, cancelled in milliseconds, after price moved toward it. */
    SPOOFING("spoofing"),

    /** A burst of messages at one price with almost no fills. */
    QUOTE_STUFFING("quote-stuffing"),

    /** An aggressive burst that moves price, then reverses. */
    MOMENTUM_IGNITION("momentum-ignition"),

    /** Disproportionate one-sided aggression in the closing minutes. */
    MARKING_THE_CLOSE("marking-the-close");

    private final String wireName;

    DetectorType(String wireName) {
        this.wireName = wireName;
    }

    /** The identifier used on the wire and in {@code docs/detectors/<name>.md}. */
    public String wireName() {
        return wireName;
    }

    /**
     * Maps a wire name back to its constant.
     *
     * @throws IllegalArgumentException for an unknown name. A detector type this build does not
     *     know is a row written by a different build, and reading it as anything else would put a
     *     wrong label on somebody's alert.
     */
    public static DetectorType ofWireName(String wireName) {
        for (DetectorType type : values()) {
            if (type.wireName.equals(wireName)) {
                return type;
            }
        }
        throw new IllegalArgumentException("unknown detector type: " + wireName);
    }
}
