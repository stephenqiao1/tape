package dev.tape.engine.ingest.itch;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Decides, from two bytes, whether a message is worth decoding.
 *
 * <h2>Why this exists in this shape</h2>
 *
 * <p>A day of ITCH is every symbol on the tape -- about 8,900 of them in the 2019-12-30 sample.
 * A consumer that wants one symbol will discard something like 99.9% of the traffic, so where the
 * discard happens is the single biggest decision in the whole parser. Decode-then-test costs a full
 * field decode per unwanted message; test-then-decode costs an array load.
 *
 * <p>The two bytes are the <b>stock locate</b> at offset 1 of every message body. Filtering on that
 * rather than on the 8-byte symbol matters for a reason beyond speed: <b>most message types do not
 * carry a symbol at all.</b> An execute, cancel, delete or replace names only an order reference.
 * A symbol-based filter could not filter them even in principle, and would have to fall back to
 * "decode it and look up the order", which is exactly the work being avoided.
 *
 * <p>The locate is assigned by the feed's own Stock Directory (type {@code R}) messages, which
 * arrive before any trading message. So this class is <em>fed</em> those as the decoder passes them
 * and consulted for everything else.
 *
 * <h2>Symbols as longs</h2>
 *
 * <p>An 8-byte ASCII symbol is packed into a {@code long}, so matching a directory entry against
 * the wanted set is an integer comparison against a small array -- no {@code String}, no
 * {@code char[]}, no allocation, and no decoding of 8,900 symbols the caller did not ask for.
 *
 * <p>Symbols are right-padded with spaces on the wire; {@link #encode} pads the same way so a
 * caller writes {@code "AAPL"} and the comparison still works.
 *
 * <h2>Allocation</h2>
 *
 * <p>Two arrays at construction and nothing afterwards. {@link #accept} and {@link #wants} are
 * allocation-free and branch-predictable.
 */
public final class ItchSymbolFilter {

    /**
     * Wanted symbols, packed. Small -- a caller asks for one or a handful -- so a linear scan is
     * faster than any hash, and is only walked once per directory message rather than per event.
     */
    private final long[] wantedSymbols;

    /**
     * Locate code to "is this wanted", indexed directly.
     *
     * <p>64 KiB, which is the whole point: the hot-path test is one array load with no hashing, no
     * probing and no branch beyond the load. Sized by the field's own width, so it cannot overflow
     * and needs no bounds logic beyond what the JVM already does.
     */
    private final boolean[] wantedLocate = new boolean[Itch50.LOCATE_COUNT];

    /** Locate to packed symbol, so a caller can name what it matched without re-reading the feed. */
    private final long[] symbolByLocate = new long[Itch50.LOCATE_COUNT];

    private final boolean acceptEverything;
    private int resolved;

    /**
     * @param symbols the symbols to admit. <b>Empty means admit everything</b>, which is what a
     *     throughput benchmark of the raw decode wants; it is not a mistake and it is not silently
     *     equivalent to admitting nothing.
     */
    public ItchSymbolFilter(String... symbols) {
        Objects.requireNonNull(symbols, "symbols");
        this.acceptEverything = symbols.length == 0;
        this.wantedSymbols = new long[symbols.length];
        for (int i = 0; i < symbols.length; i++) {
            wantedSymbols[i] = encode(symbols[i]);
        }
        if (acceptEverything) {
            Arrays.fill(wantedLocate, true);
        }
    }

    /**
     * Packs an ASCII symbol into a long, right-padded with spaces exactly as the wire is.
     *
     * @throws IllegalArgumentException for a symbol that cannot appear on the wire. Rejecting is
     *     right: a symbol longer than eight bytes silently truncated would match a different
     *     instrument, which is a wrong answer rather than a missing one.
     */
    public static long encode(String symbol) {
        Objects.requireNonNull(symbol, "symbol");
        if (symbol.isEmpty() || symbol.length() > Itch50.STOCK_BYTES) {
            throw new IllegalArgumentException(
                    "an ITCH symbol is 1 to " + Itch50.STOCK_BYTES + " characters, got: '" + symbol + "'");
        }
        long packed = 0;
        for (int i = 0; i < Itch50.STOCK_BYTES; i++) {
            char c = i < symbol.length() ? symbol.charAt(i) : ' ';
            if (c > 0x7F) {
                throw new IllegalArgumentException("an ITCH symbol is ASCII, got: '" + symbol + "'");
            }
            packed = (packed << 8) | (byte) c;
        }
        return packed;
    }

    /** The inverse, for messages and assertions. Allocates -- never called on the hot path. */
    public static String decode(long packed) {
        StringBuilder out = new StringBuilder(Itch50.STOCK_BYTES);
        for (int shift = (Itch50.STOCK_BYTES - 1) * 8; shift >= 0; shift -= 8) {
            out.append((char) ((packed >>> shift) & 0xFF));
        }
        return out.toString().strip();
    }

    /**
     * Reads a symbol straight out of a buffer without materialising it.
     *
     * <p>Absolute gets, so the buffer's position is untouched and this is safe to call from a
     * decoder that is mid-frame.
     */
    public static long readSymbol(ByteBuffer buffer, int offset) {
        // Two loads rather than eight: the field is exactly eight bytes and aligned reads of four
        // are what the hardware wants.
        long high = buffer.getInt(offset) & 0xFFFFFFFFL;
        long low = buffer.getInt(offset + 4) & 0xFFFFFFFFL;
        return (high << 32) | low;
    }

    /**
     * Records a Stock Directory entry.
     *
     * <p>Called for every {@code R} message regardless of the filter -- a directory entry for a
     * symbol nobody wants is what tells this class that its locate should be rejected, so skipping
     * them would leave every locate looking unwanted.
     */
    public void accept(int stockLocate, long packedSymbol) {
        symbolByLocate[stockLocate] = packedSymbol;
        if (acceptEverything) {
            resolved++;
            return;
        }
        for (long wanted : wantedSymbols) {
            if (wanted == packedSymbol) {
                wantedLocate[stockLocate] = true;
                resolved++;
                return;
            }
        }
    }

    /** The hot-path test: one array load. */
    public boolean wants(int stockLocate) {
        return wantedLocate[stockLocate];
    }

    /** The packed symbol a locate refers to, or 0 if no directory message has defined it. */
    public long symbolOf(int stockLocate) {
        return symbolByLocate[stockLocate];
    }

    /** How many wanted symbols the directory has actually defined so far. */
    public int resolvedSymbols() {
        return resolved;
    }

    /** How many symbols were asked for. Zero means "everything". */
    public int requestedSymbols() {
        return wantedSymbols.length;
    }
}
