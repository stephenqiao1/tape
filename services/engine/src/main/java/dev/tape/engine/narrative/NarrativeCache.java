package dev.tape.engine.narrative;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Narratives already written, keyed by {@link EvidenceDigest}.
 *
 * <p>Never pay twice for the same alert. Two things make this pay for itself rather than being
 * defensive plumbing: detectors are deterministic, so re-running a scan produces byte-identical
 * evidence and therefore identical keys; and a session's alerts genuinely repeat -- twenty-six
 * spoofing alerts on one day are twenty-six near-identical payloads, and the ones that differ only
 * in an order id still differ, while the ones that do not, do not.
 *
 * <p>Bounded, per {@code AGENTS.md} §5: LRU eviction at {@link NarrativeConfig.Cache#maxEntries}.
 * An unbounded narrative cache is a leak whose fuse is however many sessions the process outlives.
 *
 * <p>Synchronised rather than documented as single-threaded. A batch run is single-writer today,
 * but the cost of being wrong about that later is two callers corrupting a
 * {@link LinkedHashMap}'s access order, and the cost of being right about it now is one uncontended
 * lock per alert on a path that then makes a network call.
 */
public final class NarrativeCache {

    private final Map<String, Narrative> entries;
    private long hits;
    private long misses;

    public NarrativeCache(NarrativeConfig config) {
        Objects.requireNonNull(config, "config");
        int maxEntries = config.cache().maxEntries();
        // Access-order LinkedHashMap: get() promotes, and removeEldestEntry evicts the coldest.
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Narrative> eldest) {
                return size() > maxEntries;
            }
        };
    }

    /** The narrative for this digest, if one has been written. */
    public synchronized Optional<Narrative> get(String evidenceHash) {
        Narrative found = entries.get(evidenceHash);
        if (found == null) {
            misses++;
            return Optional.empty();
        }
        hits++;
        return Optional.of(found);
    }

    /**
     * Remembers a narrative.
     *
     * <p>Only successful ones are worth remembering. Caching an {@link NarrativeStatus#UNAVAILABLE}
     * would turn one unreachable vendor into a whole session with no narratives, and would survive
     * the vendor coming back.
     */
    public synchronized void put(Narrative narrative) {
        if (narrative.status() == NarrativeStatus.GENERATED) {
            entries.put(narrative.evidenceHash(), narrative);
        }
    }

    /** Lookups served from the cache. */
    public synchronized long hits() {
        return hits;
    }

    /** Lookups that had to be generated. */
    public synchronized long misses() {
        return misses;
    }

    public synchronized int size() {
        return entries.size();
    }
}
