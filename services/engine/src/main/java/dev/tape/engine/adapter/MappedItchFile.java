package dev.tape.engine.adapter;

import dev.tape.engine.ingest.itch.Itch50MessageSource;
import dev.tape.engine.ingest.itch.ItchSymbolFilter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * An ITCH file as a read-only {@link ByteBuffer}.
 *
 * <p>All the I/O in the ITCH path is here, and it is four lines of it. The decoder itself is pure
 * arithmetic over a buffer, which is what lets it be tested against bytes a test wrote by hand and
 * benchmarked without a file system in the measurement.
 *
 * <h2>Why mapped rather than read</h2>
 *
 * <p>Reading an 821 MB file into a heap array copies it once and then holds it twice -- once in the
 * page cache, once on the heap -- and puts a very large object where the collector has to think
 * about it. A mapping is the file: the decoder's absolute reads become page faults on first touch
 * and loads from the page cache after, with no copy at any point and nothing on the heap to collect.
 * That is what "zero-copy" means here, and it is the difference between a throughput figure and a
 * throughput figure that is mostly {@code memcpy}.
 *
 * <p>Read-only, so a decoder bug cannot write through to the file.
 *
 * <h2>The 2 GB limit</h2>
 *
 * <p>A single {@link FileChannel#map} is bounded by {@code Integer.MAX_VALUE}, which a full ITCH
 * day (about 12 GB) exceeds. This maps one region and <b>says so</b> rather than silently truncating:
 * a parser that quietly stopped a sixth of the way through a file would report a throughput number
 * that was real and a completeness claim that was not. Spanning a larger file means a list of
 * mappings joined at frame boundaries, which is a real change and is not pretended to be here.
 */
public final class MappedItchFile implements AutoCloseable {

    private final FileChannel channel;
    private final ByteBuffer buffer;
    private final long fileBytes;

    public MappedItchFile(Path path) {
        try {
            this.channel = FileChannel.open(path, StandardOpenOption.READ);
            this.fileBytes = channel.size();
            if (fileBytes > Integer.MAX_VALUE) {
                channel.close();
                throw new IllegalArgumentException(path + " is " + fileBytes
                        + " bytes; a single mapping is capped at " + Integer.MAX_VALUE
                        + ". Spanning a larger file needs several mappings joined at frame boundaries,"
                        + " which this class does not do -- rather than reading a prefix and calling it the file.");
            }
            // Big-endian is ByteBuffer's default and ITCH's byte order; set explicitly so the
            // agreement is visible rather than inherited.
            this.buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, fileBytes)
                    .order(ByteOrder.BIG_ENDIAN)
                    .asReadOnlyBuffer();
        } catch (IOException e) {
            throw new UncheckedIOException("could not map " + path, e);
        }
    }

    /**
     * A fresh view of the mapping.
     *
     * <p>Duplicated per call, so two readers can walk the same file at once without sharing a
     * position. The bytes are not copied.
     */
    public ByteBuffer buffer() {
        return buffer.duplicate().order(ByteOrder.BIG_ENDIAN);
    }

    public long fileBytes() {
        return fileBytes;
    }

    /** A message source over this file, filtered to the given symbols. Empty means every symbol. */
    public Itch50MessageSource messages(String... symbols) {
        return new Itch50MessageSource(buffer(), new ItchSymbolFilter(symbols));
    }

    @Override
    public void close() {
        try {
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException("could not close the ITCH mapping", e);
        }
        // The mapping itself is released when the buffer is collected. There is no supported way to
        // unmap eagerly without Unsafe or the preview FFM API, and pretending otherwise with a
        // System.gc() call would be a worse lie than saying nothing.
    }
}
