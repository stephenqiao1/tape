package dev.tape.engine.surveillance;

import dev.tape.engine.model.AlertSeverity;
import dev.tape.engine.model.Side;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A burst of messages at one price with almost no fills.
 *
 * <p>See {@code docs/detectors/quote-stuffing.md}. Two halves matter equally: the rate, and the
 * absence of trading. A genuinely fast market at a busy price trades; a stuffing burst does not,
 * because trading was never the point.
 *
 * <h2>The proxy</h2>
 *
 * <p>The task asks for the message rate of "a single participant proxy". <b>LOBSTER carries no
 * participant identity</b>, and {@code docs/data-format.md} §9.4 records that even an order id's
 * uniqueness scope is unstated. There is nobody to key on.
 *
 * <p>So the proxy is stated outright: <b>a (side, price) pair</b>. Activity is grouped by where it
 * happens, not by who did it, on the reasoning that a stuffing algorithm hammers a small number of
 * price points. It aggregates several participants at one level into one alert and splits one
 * participant working several levels across many. An alert from this detector names a price and
 * never claims to have found an actor.
 *
 * <h2>Bounds</h2>
 *
 * <p>Levels are held in an LRU capped at {@code maxTrackedLevels}; a session creates and abandons
 * price levels all day. Each level's window is capped at {@code maxWindowMessages} as well as by
 * time -- a burst far above the threshold does not need to be counted exactly to be reported, and
 * the cap keeps one pathological level from holding an unbounded deque. The LRU's iteration order
 * is used only to choose an eviction victim and never to produce an alert.
 */
public final class QuoteStuffingDetector implements Detector {

    private static final float LRU_LOAD_FACTOR = 0.75f;

    private final SurveillanceConfig.QuoteStuffing config;

    /**
     * Access-ordered, so the first entry is the least recently touched level.
     *
     * <p>Eviction is done explicitly rather than by overriding {@code removeEldestEntry}, because
     * that needs a subclass and an anonymous subclass of a Serializable type earns a {@code serial}
     * warning -- which this build treats as an error, correctly.
     */
    private final Map<LevelKey, Window> levels = new LinkedHashMap<>(16, LRU_LOAD_FACTOR, true);

    public QuoteStuffingDetector(SurveillanceConfig.QuoteStuffing config) {
        this.config = config;
    }

    @Override
    public DetectorType type() {
        return DetectorType.QUOTE_STUFFING;
    }

    @Override
    public void observe(MarketEvent event, AlertSink sink) {
        Kind kind = classify(event);
        if (kind == null) {
            return;
        }
        // A hidden execution names no price level of its own in the visible book, but it does
        // consume liquidity at its price, so it counts as a fill against that level.
        LevelKey key = new LevelKey(event.message().side(), event.message().priceTicks());
        Window window = levels.computeIfAbsent(key, unused -> new Window());
        evictLeastRecentlyUsed();
        window.add(event.seq(), event.timestampNanos(), kind, config);

        if (event.timestampNanos() < window.suppressedUntilNanos) {
            return;
        }
        if (window.messages < config.minMessages() || window.cancels < config.minCancels()) {
            return;
        }
        double fillRatio = (double) window.executions / window.messages;
        if (fillRatio > config.maxFillRatio()) {
            return;
        }

        window.suppressedUntilNanos = event.timestampNanos() + config.cooldownNanos();
        Evidence evidence = new Evidence.QuoteStuffing(
                key.side(),
                key.priceTicks(),
                window.messages,
                window.cancels,
                window.executions,
                fillRatio,
                config.windowNanos());
        String summary = String.format(
                "%d messages in %d ms at one %s level with %d fills",
                window.messages,
                config.windowNanos() / 1_000_000L,
                key.side() == Side.BUY ? "bid" : "ask",
                window.executions);
        sink.accept(new Alert(
                DetectorType.QUOTE_STUFFING,
                severity(window.messages),
                window.oldestSeq(),
                event.seq(),
                window.oldestTimestampNanos(),
                event.timestampNanos(),
                summary,
                evidence));
    }

    private void evictLeastRecentlyUsed() {
        while (levels.size() > config.maxTrackedLevels()) {
            // Access order puts the coldest level first. It has to be advanced onto that entry
            // before it can be removed; the iterator is a victim-picker, never an output.
            var iterator = levels.entrySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    /** Four times the threshold in one window is a storm rather than a busy moment. */
    private AlertSeverity severity(int messages) {
        return messages >= 4 * config.minMessages() ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
    }

    private static Kind classify(MarketEvent event) {
        return switch (event.message().type()) {
            case NEW_LIMIT_ORDER -> Kind.PLACE;
            case PARTIAL_CANCEL, DELETE -> Kind.CANCEL;
            case VISIBLE_EXECUTION, HIDDEN_EXECUTION -> Kind.EXECUTE;
            // A halt moves nothing and a cross trade's columns are undocumented; neither is an
            // order message and counting them would inflate the rate with non-events.
            case TRADING_HALT, CROSS_TRADE -> null;
        };
    }

    @Override
    public void reset() {
        levels.clear();
    }

    private enum Kind {
        PLACE,
        CANCEL,
        EXECUTE
    }

    private record LevelKey(Side side, long priceTicks) {}

    /** A rolling count over one price level. Counters are maintained incrementally, not rescanned. */
    private static final class Window {

        private final ArrayDeque<Entry> entries = new ArrayDeque<>();
        private int messages;
        private int cancels;
        private int executions;
        private long suppressedUntilNanos = Long.MIN_VALUE;

        void add(long seq, long timestampNanos, Kind kind, SurveillanceConfig.QuoteStuffing config) {
            long earliest = timestampNanos - config.windowNanos();
            while (!entries.isEmpty() && entries.peekFirst().timestampNanos() < earliest) {
                remove(entries.removeFirst());
            }
            while (entries.size() >= config.maxWindowMessages()) {
                remove(entries.removeFirst());
            }
            entries.addLast(new Entry(seq, timestampNanos, kind));
            messages++;
            if (kind == Kind.CANCEL) {
                cancels++;
            } else if (kind == Kind.EXECUTE) {
                executions++;
            }
        }

        private void remove(Entry entry) {
            messages--;
            if (entry.kind() == Kind.CANCEL) {
                cancels--;
            } else if (entry.kind() == Kind.EXECUTE) {
                executions--;
            }
        }

        long oldestSeq() {
            Entry oldest = entries.peekFirst();
            return oldest == null ? 1L : oldest.seq();
        }

        long oldestTimestampNanos() {
            Entry oldest = entries.peekFirst();
            return oldest == null ? 0L : oldest.timestampNanos();
        }
    }

    private record Entry(long seq, long timestampNanos, Kind kind) {}
}
