package dev.tape.engine.ingest.itch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.management.ThreadMXBean;
import dev.tape.engine.adapter.LobsterMessageSource;
import dev.tape.engine.ingest.MessageSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * "Zero allocation in the hot path", in bytes rather than in a comment.
 *
 * <p>The claim is the reason this parser is shaped the way it is -- a cursor instead of an iterator,
 * primitive fields instead of a message object, a hand-rolled open-addressing index instead of a
 * {@code HashMap} -- and it is exactly the kind of claim that quietly stops being true. One
 * {@code String.format} in an error path, one autoboxed {@code Long}, one lambda capture in a loop,
 * and the number goes from zero to hundreds of bytes per message with every test still green.
 *
 * <h2>How it is measured</h2>
 *
 * <p>{@link ThreadMXBean#getCurrentThreadAllocatedBytes()} is HotSpot's own count of bytes this
 * thread has handed out of its allocation buffers. It is exact, not sampled, and it counts objects
 * the garbage collector would never report because they die immediately -- which is precisely the
 * kind this test exists to find.
 *
 * <p>Every pass is warmed first. Class loading, lambda bootstrapping and the first resolution of a
 * constant pool entry all allocate, and all of it is charged to whichever thread happens to trigger
 * it; without a warm-up the first pass measures the JVM starting up rather than the decoder running.
 *
 * <h2>Why this fails rather than skips on an unsupported JVM</h2>
 *
 * <p>A skipped test still reports green. If this repository's central performance claim can stop
 * being checked because a JVM did not support a bean, it will eventually stop being checked without
 * anybody noticing. The toolchain is pinned to Java 21 in {@code build.gradle.kts}; if the bean is
 * missing, that is a fact about the build worth failing over.
 */
class ItchAllocationTest {

    /**
     * The golden slice, repeated. 200 copies is ~7 MB and ~198,800 frames -- enough that a single
     * stray allocation per message would show up as hundreds of kilobytes rather than as noise, and
     * small enough to run in well under a second.
     *
     * <p>Real bytes rather than synthetic ones, so the mix of message types, the branch pattern
     * through the decode switch and the order-index traffic are all the shapes the format actually
     * produces.
     */
    private static final int REPEATS = 200;

    private static final String SLICE = "golden/itch/first-100-per-type.itch50";
    private static final String LOBSTER_CSV = "golden/lobster/aapl-2012-06-21/message_first_1000.csv";

    private static ThreadMXBean threads;
    private static byte[] stream;

    @BeforeAll
    static void setUp() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        assertThat(bean)
                .as("this test measures allocation with HotSpot's thread allocation counter")
                .isInstanceOf(ThreadMXBean.class);
        threads = (ThreadMXBean) bean;
        assertThat(threads.isThreadAllocatedMemorySupported())
                .as("thread allocation accounting must be available for the zero-allocation claim"
                        + " to be checkable at all")
                .isTrue();
        threads.setThreadAllocatedMemoryEnabled(true);

        byte[] slice = resourceBytes(SLICE);
        stream = new byte[slice.length * REPEATS];
        for (int i = 0; i < REPEATS; i++) {
            System.arraycopy(slice, 0, stream, i * slice.length, slice.length);
        }
    }

    /**
     * The decoder alone: frames in, fields out, no normalisation and no order index.
     *
     * <p>The strictest of the three, and the one that has to be exactly zero. There is no
     * {@code new} anywhere on this path, so anything above zero means something the source does not
     * show -- boxing, a varargs array, a captured lambda -- has crept in.
     */
    @Test
    void decodingAllocatesNothingPerMessage() {
        ByteBuffer buffer = ByteBuffer.wrap(stream);
        ItchSymbolFilter filter = new ItchSymbolFilter();

        long messages = warmUpDecode(buffer, filter);

        Itch50Decoder decoder = new Itch50Decoder(buffer.duplicate(), new ItchSymbolFilter());
        long before = threads.getCurrentThreadAllocatedBytes();
        long decoded = 0;
        while (decoder.next()) {
            decoded++;
        }
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(decoded)
                .as("the measured pass must have done the same work as the warm-up")
                .isEqualTo(messages);
        report("ITCH decode        %,10d messages   %,8d bytes allocated   %.4f bytes/message"
                .formatted(decoded, allocated, (double) allocated / decoded));
        assertThat(allocated)
                .as("the decoder allocates nothing, per message or otherwise")
                .isZero();
    }

    /**
     * The whole path a consumer actually uses: decode, enrich from the order index, normalise.
     *
     * <p>This is the number the task asks for. It includes the order index, whose {@code put},
     * {@code find} and {@code removeAt} run on every event, and the replace expansion that turns one
     * {@code U} into two events.
     *
     * <p>It is allowed to be non-zero only for table growth, which is amortised and reported
     * separately -- so the assertion is on the resize count as well as on the bytes, because "zero
     * bytes because the table happened not to grow" is a different statement from "zero bytes".
     */
    @Test
    void normalisingToBookEventsAllocatesNothingPerMessage() {
        long events = warmUpNormalise();

        Itch50MessageSource source = new Itch50MessageSource(ByteBuffer.wrap(stream), new ItchSymbolFilter());
        long produced = 0;
        long shares = 0;
        long allocated;
        try (source) {
            long before = threads.getCurrentThreadAllocatedBytes();
            while (source.next()) {
                produced++;
                // Touch the accessors: an unread cursor could in principle be optimised away, and
                // the point is to measure the work a consumer causes, not the work the JIT can skip.
                shares += source.shares() + source.priceTicks() + source.type().ordinal();
            }
            allocated = threads.getCurrentThreadAllocatedBytes() - before;
        }

        assertThat(produced).isEqualTo(events);
        assertThat(shares).as("the accessors were actually read").isPositive();
        report("ITCH normalise     %,10d events     %,8d bytes allocated   %.4f bytes/event"
                .formatted(produced, allocated, (double) allocated / produced));
        report("                   order index: %,d live, %d resizes, %,d events on unseen orders"
                .formatted(source.orders().size(), source.orders().resizes(), source.unknownOrderEvents()));

        assertThat(source.orders().resizes())
                .as("a resize is the only allocation this path can make; the index was sized for the"
                        + " filtered symbols and must not have grown")
                .isZero();
        assertThat(allocated)
                .as("decode, enrich and normalise allocate nothing per event")
                .isZero();
    }

    /**
     * The LOBSTER path, measured the same way, so the comparison is a number and not an assertion
     * about design.
     *
     * <p>It allocates a {@link dev.tape.engine.model.MarketMessage} per row plus the {@code String}
     * the row arrived as, and it is not being criticised for it -- a CSV reader that returns records
     * is the right shape for a CSV reader. The point of putting the two on one page is that the
     * difference is structural: the binary path can be a cursor because its fields are at fixed
     * offsets in bytes somebody already mapped, and a text path cannot, because its fields do not
     * exist until they are parsed out of a line.
     *
     * <p>No upper bound is asserted. This measures the existing reader, and pinning a number to it
     * here would turn an unrelated change to that reader into a failure in the ITCH test suite.
     */
    @Test
    void reportsWhatTheLobsterPathAllocatesForComparison() {
        Path csv = resourcePath(LOBSTER_CSV);
        drain(new LobsterMessageSource(csv)); // warm-up
        drain(new LobsterMessageSource(csv));

        long before = threads.getCurrentThreadAllocatedBytes();
        long rows = drain(new LobsterMessageSource(csv));
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(rows).as("the committed LOBSTER golden is 1,000 rows").isEqualTo(1_000);
        report("LOBSTER CSV        %,10d rows       %,8d bytes allocated   %.1f bytes/row"
                .formatted(rows, allocated, (double) allocated / rows));
        assertThat(allocated)
                .as("the CSV path allocates per row -- this is the baseline, not a defect")
                .isPositive();
    }

    // --- helpers --------------------------------------------------------------------------

    /** Two full passes, so the measured one meets warm code and a resolved constant pool. */
    private static long warmUpDecode(ByteBuffer buffer, ItchSymbolFilter filter) {
        long count = 0;
        for (int pass = 0; pass < 2; pass++) {
            Itch50Decoder decoder = new Itch50Decoder(buffer.duplicate(), filter);
            count = 0;
            while (decoder.next()) {
                count++;
            }
        }
        return count;
    }

    private static long warmUpNormalise() {
        long count = 0;
        for (int pass = 0; pass < 2; pass++) {
            count = drain(new Itch50MessageSource(ByteBuffer.wrap(stream), new ItchSymbolFilter()));
        }
        return count;
    }

    private static long drain(MessageSource source) {
        long count = 0;
        try (MessageSource open = source) {
            while (open.next()) {
                count++;
            }
        }
        return count;
    }

    private static byte[] resourceBytes(String name) {
        try (InputStream in = ItchAllocationTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("missing test resource " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + name, e);
        }
    }

    private static Path resourcePath(String name) {
        URL url = ItchAllocationTest.class.getClassLoader().getResource(name);
        if (url == null) {
            throw new IllegalStateException("missing test resource " + name);
        }
        try {
            return Path.of(url.toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException("could not resolve " + name, e);
        }
    }

    /** Measured numbers belong in the build log, not only in an assertion. */
    @SuppressWarnings("java:S106")
    private static void report(String text) {
        System.out.println(text);
    }
}
