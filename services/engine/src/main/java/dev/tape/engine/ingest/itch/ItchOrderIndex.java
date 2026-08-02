package dev.tape.engine.ingest.itch;

import java.util.Arrays;

/**
 * Order reference to price, side and remaining shares.
 *
 * <h2>Why a parser needs this at all</h2>
 *
 * <p>This is the substantive difference between ITCH and LOBSTER, and it is not a small one.
 *
 * <p>A LOBSTER row carries price and direction on <em>every</em> event, including cancels and
 * executions -- the vendor has already resolved them for you. ITCH does not: an {@code E},
 * {@code C}, {@code X}, {@code D} or {@code U} names an <b>order reference and nothing else</b>. No
 * price, no side, not even a symbol beyond the locate code.
 *
 * <p>So anything that turns ITCH into book-applicable events has to remember, for every live order,
 * what price and side it was added at. {@code OrderBook.reduce} looks a level up by price and side
 * before it does anything else; handed a delete with neither, it cannot proceed. That is what this
 * class is: the minimum state the format forces on its reader.
 *
 * <h2>Why it is hand-rolled</h2>
 *
 * <p>{@code HashMap<Long, Order>} would box the key, allocate a node per order, allocate a value
 * per order, and chase two pointers per lookup. On the hot path that is the allocation this whole
 * package exists to avoid.
 *
 * <p>So: open addressing with linear probing over four primitive arrays. One array load and a
 * comparison in the common case, no indirection, no per-order object, and -- after construction --
 * no allocation at all until a resize.
 *
 * <h2>Bounds</h2>
 *
 * <p>Bounded by the live orders of the <em>filtered</em> symbols, which is the second reason the
 * filter runs before decoding: an unfiltered run would index every resting order on the tape.
 * Entries are removed on delete and on full execution, so the table tracks the book rather than the
 * day. It grows by doubling when load exceeds one half, which allocates -- so the initial capacity
 * is generous and {@link #resizes()} is exposed, because a resize in the middle of a throughput
 * measurement is something the measurement should be able to see.
 *
 * <p>Tombstone-free: a removal repairs the probe chain by moving the entries behind it, so a
 * long-running stream of adds and deletes does not degrade into a table of gravestones.
 */
public final class ItchOrderIndex {

    /** An empty slot. Order reference 0 is never a real ITCH order, so it doubles as the marker. */
    private static final long EMPTY = 0L;

    private static final int MIN_CAPACITY = 1 << 10;

    private long[] orderRefs;
    private long[] priceTicks;
    private int[] remainingShares;
    private byte[] sides;

    private int mask;
    private int size;
    private int growAt;
    private int resizes;

    public ItchOrderIndex() {
        this(1 << 16);
    }

    /**
     * @param expectedOrders sized to the live orders of the symbols being followed. Rounded up to a
     *     power of two and doubled, so the table starts below its own load factor.
     */
    public ItchOrderIndex(int expectedOrders) {
        int capacity = Math.max(MIN_CAPACITY, Integer.highestOneBit(Math.max(1, expectedOrders) - 1) << 2);
        allocate(capacity);
    }

    private void allocate(int capacity) {
        orderRefs = new long[capacity];
        priceTicks = new long[capacity];
        remainingShares = new int[capacity];
        sides = new byte[capacity];
        mask = capacity - 1;
        growAt = capacity >>> 1;
    }

    /**
     * Mixes the reference before masking.
     *
     * <p>ITCH order references are close to sequential, so the low bits alone would map long runs of
     * consecutive orders onto consecutive slots -- which is fine until deletions arrive out of order
     * and the probe chains grow. This is the finaliser from splitmix64: a few instructions for a
     * well-distributed result.
     */
    private static long mix(long reference) {
        long h = reference;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return h;
    }

    /** Records an order. An existing reference is overwritten -- the feed reuses references. */
    public void put(long orderRef, long price, byte side, int shares) {
        if (size >= growAt) {
            grow();
        }
        int slot = (int) (mix(orderRef)) & mask;
        while (true) {
            long occupant = orderRefs[slot];
            if (occupant == EMPTY) {
                orderRefs[slot] = orderRef;
                priceTicks[slot] = price;
                sides[slot] = side;
                remainingShares[slot] = shares;
                size++;
                return;
            }
            if (occupant == orderRef) {
                priceTicks[slot] = price;
                sides[slot] = side;
                remainingShares[slot] = shares;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    /**
     * The slot holding a reference, or {@code -1}.
     *
     * <p>Returning an index rather than a value object is what keeps this allocation-free: the
     * caller reads the three fields it needs through {@link #priceAt}, {@link #sideAt} and
     * {@link #sharesAt} without anything being built to carry them.
     */
    public int find(long orderRef) {
        int slot = (int) (mix(orderRef)) & mask;
        while (true) {
            long occupant = orderRefs[slot];
            if (occupant == orderRef) {
                return slot;
            }
            if (occupant == EMPTY) {
                return -1;
            }
            slot = (slot + 1) & mask;
        }
    }

    public long priceAt(int slot) {
        return priceTicks[slot];
    }

    public byte sideAt(int slot) {
        return sides[slot];
    }

    public int sharesAt(int slot) {
        return remainingShares[slot];
    }

    /** Reduces an order's remaining size. The caller has already checked the slot exists. */
    public void reduceAt(int slot, int by) {
        remainingShares[slot] -= by;
    }

    /**
     * Removes the entry at a slot and repairs the probe chain behind it.
     *
     * <p>The standard open-addressing deletion: walk forward from the hole and pull back any entry
     * whose ideal slot is at or before it, so no lookup can be cut short by the gap. A tombstone
     * would be simpler and would slowly fill a table that sees millions of adds and deletes a day.
     */
    public void removeAt(int slot) {
        orderRefs[slot] = EMPTY;
        size--;

        int hole = slot;
        int probe = (slot + 1) & mask;
        while (true) {
            long candidate = orderRefs[probe];
            if (candidate == EMPTY) {
                return;
            }
            int ideal = (int) (mix(candidate)) & mask;
            // Is `ideal` at or before `hole` in the circular order starting at `hole`? If so this
            // entry may be moved back without becoming unreachable.
            if (((probe - ideal) & mask) >= ((probe - hole) & mask)) {
                orderRefs[hole] = candidate;
                priceTicks[hole] = priceTicks[probe];
                sides[hole] = sides[probe];
                remainingShares[hole] = remainingShares[probe];
                orderRefs[probe] = EMPTY;
                hole = probe;
            }
            probe = (probe + 1) & mask;
        }
    }

    private void grow() {
        long[] oldRefs = orderRefs;
        long[] oldPrices = priceTicks;
        int[] oldShares = remainingShares;
        byte[] oldSides = sides;

        allocate(oldRefs.length << 1);
        size = 0;
        resizes++;
        for (int i = 0; i < oldRefs.length; i++) {
            if (oldRefs[i] != EMPTY) {
                put(oldRefs[i], oldPrices[i], oldSides[i], oldShares[i]);
            }
        }
    }

    /** Live orders. */
    public int size() {
        return size;
    }

    public int capacity() {
        return orderRefs.length;
    }

    /** How many times the table has doubled. Non-zero means the hot path allocated. */
    public int resizes() {
        return resizes;
    }

    public void clear() {
        Arrays.fill(orderRefs, EMPTY);
        size = 0;
    }
}
