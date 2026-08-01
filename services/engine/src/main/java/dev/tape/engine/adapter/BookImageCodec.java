package dev.tape.engine.adapter;

import dev.tape.engine.book.BookImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Encodes a {@link BookImage} to bytes and back.
 *
 * <p>Format is specified in {@code docs/snapshot-format.md}; the short version is LEB128 varints
 * with zigzag for signed values, prices delta-encoded within a side and order ids delta-encoded
 * within a level. Those deltas are what make it small: levels sit a tick or two apart and ids
 * issued around the same time are numerically close, so almost every value lands in one or two
 * bytes instead of eight.
 *
 * <p>Encoding is deterministic. The same book always produces the same bytes, which is what lets a
 * test assert two books are identical by comparing their images byte for byte.
 *
 * <p>A decoder refuses a version it does not know rather than reading an old layout as if it were
 * the current one, which would produce a plausible and wrong book.
 */
public final class BookImageCodec {

    /** {@code TAPEBK1} -- magic plus format version, so a stray blob is rejected on sight. */
    private static final byte[] MAGIC = {'T', 'A', 'P', 'E', 'B', 'K'};

    /** Bump on any layout change. Stored alongside every snapshot row. */
    public static final short FORMAT_VERSION = 1;

    private BookImageCodec() {}

    public static byte[] encode(BookImage image) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        out.writeBytes(MAGIC);
        writeUnsigned(out, FORMAT_VERSION);
        writeSigned(out, image.unmatchedReductions());
        writeSigned(out, image.nextSyntheticId());
        writeSide(out, image.bids());
        writeSide(out, image.asks());
        return out.toByteArray();
    }

    private static void writeSide(ByteArrayOutputStream out, List<BookImage.Level> levels) {
        writeUnsigned(out, levels.size());
        long previousPrice = 0;
        for (BookImage.Level level : levels) {
            // Signed delta: bids descend, asks ascend, so one of the two is always negative.
            writeSigned(out, level.priceTicks() - previousPrice);
            previousPrice = level.priceTicks();

            writeUnsigned(out, level.orders().size());
            long previousId = 0;
            for (BookImage.Order order : level.orders()) {
                writeSigned(out, order.orderId() - previousId);
                previousId = order.orderId();
                writeUnsigned(out, order.shares());
            }
        }
    }

    public static BookImage decode(byte[] bytes) {
        Cursor cursor = new Cursor(bytes);
        for (byte expected : MAGIC) {
            if (cursor.readByte() != expected) {
                throw new IllegalArgumentException("not a tape book image: bad magic");
            }
        }
        long version = cursor.readUnsigned();
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException(
                    "unsupported book image version " + version + "; this build reads " + FORMAT_VERSION);
        }
        long unmatchedReductions = cursor.readSigned();
        long nextSyntheticId = cursor.readSigned();
        List<BookImage.Level> bids = readSide(cursor);
        List<BookImage.Level> asks = readSide(cursor);
        if (cursor.remaining() != 0) {
            throw new IllegalArgumentException("book image has " + cursor.remaining() + " trailing bytes");
        }
        return new BookImage(bids, asks, unmatchedReductions, nextSyntheticId);
    }

    private static List<BookImage.Level> readSide(Cursor cursor) {
        int levelCount = cursor.readSize();
        List<BookImage.Level> levels = new ArrayList<>(levelCount);
        long price = 0;
        for (int i = 0; i < levelCount; i++) {
            price += cursor.readSigned();
            int orderCount = cursor.readSize();
            List<BookImage.Order> orders = new ArrayList<>(orderCount);
            long orderId = 0;
            for (int j = 0; j < orderCount; j++) {
                orderId += cursor.readSigned();
                long shares = cursor.readUnsigned();
                if (shares > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("shares do not fit in an int: " + shares);
                }
                orders.add(new BookImage.Order(orderId, (int) shares));
            }
            levels.add(new BookImage.Level(price, orders));
        }
        return levels;
    }

    // --- LEB128 -------------------------------------------------------------------

    private static void writeUnsigned(ByteArrayOutputStream out, long value) {
        long remaining = value;
        while ((remaining & ~0x7FL) != 0) {
            out.write((int) ((remaining & 0x7F) | 0x80));
            remaining >>>= 7;
        }
        out.write((int) remaining);
    }

    /** Zigzag: small negatives cost one byte instead of ten. */
    private static void writeSigned(ByteArrayOutputStream out, long value) {
        writeUnsigned(out, (value << 1) ^ (value >> 63));
    }

    private static final class Cursor {

        private final byte[] bytes;
        private int position;

        Cursor(byte[] bytes) {
            this.bytes = bytes;
        }

        byte readByte() {
            if (position >= bytes.length) {
                throw new IllegalArgumentException("book image truncated at byte " + position);
            }
            return bytes[position++];
        }

        long readUnsigned() {
            long value = 0;
            int shift = 0;
            while (true) {
                byte b = readByte();
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
                if (shift > 63) {
                    throw new IllegalArgumentException("varint longer than 64 bits at byte " + position);
                }
            }
        }

        long readSigned() {
            long raw = readUnsigned();
            return (raw >>> 1) ^ -(raw & 1);
        }

        int readSize() {
            long size = readUnsigned();
            if (size > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("implausible collection size in book image: " + size);
            }
            return (int) size;
        }

        int remaining() {
            return bytes.length - position;
        }
    }
}
