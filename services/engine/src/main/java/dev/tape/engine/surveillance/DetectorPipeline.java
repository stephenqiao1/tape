package dev.tape.engine.surveillance;

import java.util.List;
import java.util.Objects;

/**
 * All five rules over one message stream.
 *
 * <p>The same object runs during a replay and during a batch scan, which is the point: a detector
 * that behaved differently in the two would make the alert list in the viewer disagree with the
 * alert table, and there would be no way to say which was right.
 *
 * <p>Detectors are consulted in a fixed order, so alerts raised on the same message always come out
 * in the same order. Nothing here filters or ranks -- a pipeline that quietly suppressed alerts
 * would be a threshold nobody could find.
 */
public final class DetectorPipeline {

    private final List<Detector> detectors;

    public DetectorPipeline(SurveillanceConfig config) {
        Objects.requireNonNull(config, "config");
        this.detectors = List.of(
                new LayeringDetector(config.layering()),
                new SpoofingDetector(config.spoofing()),
                new QuoteStuffingDetector(config.quoteStuffing()),
                new MomentumIgnitionDetector(config.momentumIgnition()),
                new MarkingTheCloseDetector(config.markingTheClose()));
    }

    /** The rules, in the order they are consulted. */
    public List<Detector> detectors() {
        return detectors;
    }

    public void observe(MarketEvent event, AlertSink sink) {
        for (Detector detector : detectors) {
            detector.observe(event, sink);
        }
    }

    /**
     * Closes the session out.
     *
     * <p>Must be called after the last message, or rules that can only be decided at the end --
     * marking the close, which needs to know there are no more minutes -- silently never fire.
     */
    public void sessionEnded(long lastSeq, long lastTimestampNanos, AlertSink sink) {
        for (Detector detector : detectors) {
            detector.sessionEnded(lastSeq, lastTimestampNanos, sink);
        }
    }

    public void reset() {
        for (Detector detector : detectors) {
            detector.reset();
        }
    }
}
