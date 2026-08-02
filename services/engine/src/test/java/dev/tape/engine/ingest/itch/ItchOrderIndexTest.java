package dev.tape.engine.ingest.itch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The hand-rolled map that ITCH forces on its reader.
 *
 * <p>A wrong answer here does not look like a crash. A probe chain broken by a deletion makes
 * {@code find} return {@code -1} for an order that is still live, and the source then quietly counts
 * that as pre-existing liquidity and drops the event -- a book that is short a few thousand shares
 * and no exception anywhere. So the tests here are mostly about deletion.
 */
class ItchOrderIndexTest {

    /**
     * A deterministic generator. {@code java.util.Random} would do, but the arithmetic is three
     * lines and this keeps the fixture readable and pinned across JDKs.
     */
    private static long nextRandom(long state) {
        long h = state + 0x9E3779B97F4A7C15L;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    @Test
    void storesAndReadsBackEveryFieldAnOrderCarries() {
        ItchOrderIndex index = new ItchOrderIndex();
        index.put(8_881L, 1_605_800L, Itch50.SIDE_BUY, 2_000);

        int slot = index.find(8_881L);
        assertThat(slot).isNotNegative();
        assertThat(index.priceAt(slot)).isEqualTo(1_605_800L);
        assertThat(index.sideAt(slot)).isEqualTo(Itch50.SIDE_BUY);
        assertThat(index.sharesAt(slot)).isEqualTo(2_000);
        assertThat(index.size()).isEqualTo(1);
    }

    @Test
    void reportsAnAbsentOrder() {
        ItchOrderIndex index = new ItchOrderIndex();
        index.put(1L, 100L, Itch50.SIDE_BUY, 10);

        assertThat(index.find(2L)).isEqualTo(-1);
    }

    /**
     * The feed reuses order references over a day, so a second add on the same reference is the
     * order that exists now -- not a duplicate to be rejected and not a second entry.
     */
    @Test
    void overwritesAReusedReferenceRatherThanKeepingTwo() {
        ItchOrderIndex index = new ItchOrderIndex();
        index.put(42L, 100L, Itch50.SIDE_BUY, 10);
        index.put(42L, 200L, Itch50.SIDE_SELL, 20);

        int slot = index.find(42L);
        assertThat(index.priceAt(slot)).isEqualTo(200L);
        assertThat(index.sideAt(slot)).isEqualTo(Itch50.SIDE_SELL);
        assertThat(index.sharesAt(slot)).isEqualTo(20);
        assertThat(index.size()).as("a reused reference is one order, not two").isEqualTo(1);
    }

    @Test
    void reducesAnOrderInPlace() {
        ItchOrderIndex index = new ItchOrderIndex();
        index.put(7L, 100L, Itch50.SIDE_BUY, 500);

        int slot = index.find(7L);
        index.reduceAt(slot, 200);

        assertThat(index.sharesAt(slot)).isEqualTo(300);
        assertThat(index.priceAt(slot))
                .as("a partial cancel does not move the order")
                .isEqualTo(100L);
    }

    // --- deletion, which is where an open-addressing table goes wrong ---------------------

    /**
     * Deleting from the middle of a probe chain must not orphan what is behind it.
     *
     * <p>Built to collide on purpose: three references that hash to the same slot, so they occupy
     * consecutive slots, and the middle one is removed. A naive {@code orderRefs[slot] = 0} leaves a
     * gap that stops the scan, and the third order becomes invisible while still resting in the
     * book.
     */
    @Test
    void repairsTheProbeChainWhenAMiddleEntryIsRemoved() {
        ItchOrderIndex index = new ItchOrderIndex(1024);
        long[] colliding = collidingReferences(index, 3);

        for (int i = 0; i < colliding.length; i++) {
            index.put(colliding[i], 100L + i, Itch50.SIDE_BUY, 10 + i);
        }

        index.removeAt(index.find(colliding[1]));

        assertThat(index.find(colliding[1])).as("the removed one is gone").isEqualTo(-1);
        assertThat(index.find(colliding[0])).as("the one before the hole").isNotNegative();
        int third = index.find(colliding[2]);
        assertThat(third).as("the one behind the hole must still be reachable").isNotNegative();
        assertThat(index.sharesAt(third)).isEqualTo(12);
        assertThat(index.priceAt(third)).isEqualTo(102L);
        assertThat(index.size()).isEqualTo(2);
    }

    @Test
    void repairsTheProbeChainWhenTheHeadOfItIsRemoved() {
        ItchOrderIndex index = new ItchOrderIndex(1024);
        long[] colliding = collidingReferences(index, 4);
        for (int i = 0; i < colliding.length; i++) {
            index.put(colliding[i], 100L + i, Itch50.SIDE_SELL, 10 + i);
        }

        index.removeAt(index.find(colliding[0]));

        for (int i = 1; i < colliding.length; i++) {
            int slot = index.find(colliding[i]);
            assertThat(slot).as("reference %d after removing the chain head", i).isNotNegative();
            assertThat(index.priceAt(slot)).isEqualTo(100L + i);
            assertThat(index.sideAt(slot)).isEqualTo(Itch50.SIDE_SELL);
            assertThat(index.sharesAt(slot)).isEqualTo(10 + i);
        }
    }

    /**
     * The behaviour that actually matters, checked against a {@link HashMap} over a long churn.
     *
     * <p>60,000 operations of add, reduce, delete and reference reuse, in a fixed order, with a
     * reference JDK map alongside. This is the shape of a real symbol's day -- adds and deletes
     * interleaved, references reused, the table crossing its own resize threshold -- and it is the
     * only thing that would catch a probe-repair bug that needs a specific arrangement to appear.
     */
    @Test
    void matchesAReferenceMapAcrossASustainedChurn() {
        ItchOrderIndex index = new ItchOrderIndex(1024);
        Map<Long, long[]> reference = new HashMap<>(); // ref -> {price, side, shares}
        List<Long> live = new ArrayList<>(); // the same keys, for an O(1) pick

        long state = 20_191_230L;
        long nextRef = 1;
        for (int step = 0; step < 60_000; step++) {
            state = nextRandom(state);
            int action = Math.floorMod(state, 100);

            if (action < 45 || live.isEmpty()) {
                // Add. References are near-sequential on the real feed, which is the case the
                // hash mixing exists for, so they are near-sequential here too.
                long ref = nextRef++;
                long price = 1_000_000L + Math.floorMod(state >>> 8, 10_000);
                byte side = (state & 1) == 0 ? Itch50.SIDE_BUY : Itch50.SIDE_SELL;
                int shares = 1 + Math.floorMod(state >>> 20, 1_000);
                index.put(ref, price, side, shares);
                reference.put(ref, new long[] {price, side, shares});
                live.add(ref);
            } else {
                int which = Math.floorMod(state >>> 40, live.size());
                long ref = live.get(which);
                long[] want = reference.get(ref);
                int slot = index.find(ref);
                assertThat(slot).as("live order %d at step %d", ref, step).isNotNegative();

                if (action < 75) {
                    // Reduce, sometimes to nothing.
                    int by = 1 + (int) Math.floorMod(state >>> 33, want[2]);
                    index.reduceAt(slot, by);
                    want[2] -= by;
                    if (want[2] <= 0) {
                        index.removeAt(slot);
                        reference.remove(ref);
                        swapRemove(live, which);
                    }
                } else if (action < 92) {
                    index.removeAt(slot);
                    reference.remove(ref);
                    swapRemove(live, which);
                } else {
                    // Reference reuse: the same reference, new terms.
                    long price = 2_000_000L + Math.floorMod(state >>> 12, 10_000);
                    index.put(ref, price, Itch50.SIDE_BUY, 500);
                    reference.put(ref, new long[] {price, Itch50.SIDE_BUY, 500});
                }
            }
        }

        assertThat(index.size()).as("live orders").isEqualTo(reference.size());
        for (Map.Entry<Long, long[]> entry : reference.entrySet()) {
            int slot = index.find(entry.getKey());
            assertThat(slot).as("order %d survived the churn", entry.getKey()).isNotNegative();
            assertThat(index.priceAt(slot)).isEqualTo(entry.getValue()[0]);
            assertThat(index.sideAt(slot)).isEqualTo((byte) entry.getValue()[1]);
            assertThat(index.sharesAt(slot)).isEqualTo((int) entry.getValue()[2]);
        }
        assertThat(index.resizes())
                .as("60k operations from 1024 slots must have grown the table")
                .isPositive();
    }

    // --- growth ---------------------------------------------------------------------------

    @Test
    void growsWithoutLosingOrCorruptingAnything() {
        ItchOrderIndex index = new ItchOrderIndex(1);
        int startingCapacity = index.capacity();

        int count = startingCapacity * 4;
        for (int i = 1; i <= count; i++) {
            index.put(i, 1_000L + i, i % 2 == 0 ? Itch50.SIDE_BUY : Itch50.SIDE_SELL, i);
        }

        assertThat(index.capacity()).isGreaterThan(startingCapacity);
        assertThat(index.resizes()).isPositive();
        assertThat(index.size()).isEqualTo(count);
        for (int i = 1; i <= count; i++) {
            int slot = index.find(i);
            assertThat(slot).as("order %d after %d resizes", i, index.resizes()).isNotNegative();
            assertThat(index.priceAt(slot)).isEqualTo(1_000L + i);
            assertThat(index.sharesAt(slot)).isEqualTo(i);
        }
    }

    /**
     * A table that only ever grows would be a leak on a day-long stream.
     *
     * <p>Deletes are what keep it bounded, so a million adds each followed by its delete must not
     * resize past the first handful -- the table tracks the live book, not the day's traffic.
     */
    @Test
    void staysBoundedWhenEveryOrderIsDeleted() {
        ItchOrderIndex index = new ItchOrderIndex(1024);
        int capacityBefore = index.capacity();

        for (long ref = 1; ref <= 200_000; ref++) {
            index.put(ref, 1_000L, Itch50.SIDE_BUY, 100);
            index.removeAt(index.find(ref));
        }

        assertThat(index.size()).isZero();
        assertThat(index.capacity())
                .as("adds matched by deletes must not grow the table -- no tombstones")
                .isEqualTo(capacityBefore);
        assertThat(index.resizes()).isZero();
    }

    @Test
    void clearEmptiesTheTableWithoutReallocatingIt() {
        ItchOrderIndex index = new ItchOrderIndex(1024);
        for (long ref = 1; ref <= 100; ref++) {
            index.put(ref, 1_000L, Itch50.SIDE_BUY, 10);
        }
        int capacity = index.capacity();

        index.clear();

        assertThat(index.size()).isZero();
        assertThat(index.find(50L)).isEqualTo(-1);
        assertThat(index.capacity()).isEqualTo(capacity);
    }

    // --- helpers ---------------------------------------------------------------------------

    /**
     * References that land on the same slot, found by trial rather than by re-deriving the hash.
     *
     * <p>Re-implementing {@code mix} here would make the test agree with a copy of the code it is
     * testing. Probing the real table for a collision keeps it honest, and there are plenty: any
     * 1024-slot table collides within a few thousand tries.
     */
    private static long[] collidingReferences(ItchOrderIndex index, int howMany) {
        // An empty table of the same capacity, so a lone entry lands on its ideal slot with no
        // probing to confuse the comparison. `capacity / 2` is the argument that reproduces a given
        // capacity, and it is asserted rather than assumed.
        ItchOrderIndex scratch = new ItchOrderIndex(index.capacity() / 2);
        assertThat(scratch.capacity())
                .as("the probe table must have the same shape as the one under test")
                .isEqualTo(index.capacity());

        scratch.put(1L, 0L, Itch50.SIDE_BUY, 1);
        int target = scratch.find(1L);

        long[] found = new long[howMany];
        found[0] = 1L;
        int have = 1;
        for (long candidate = 2; candidate < 10_000_000 && have < howMany; candidate++) {
            scratch.clear();
            scratch.put(candidate, 0L, Itch50.SIDE_BUY, 1);
            if (scratch.find(candidate) == target) {
                found[have++] = candidate;
            }
        }
        if (have < howMany) {
            throw new AssertionError("could not find " + howMany + " colliding references");
        }
        return found;
    }

    private static void swapRemove(List<Long> list, int at) {
        list.set(at, list.get(list.size() - 1));
        list.remove(list.size() - 1);
    }
}
