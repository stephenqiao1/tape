package dev.tape.engine.bench;

import dev.tape.engine.adapter.LobsterMessageSource;
import dev.tape.engine.adapter.MappedItchFile;
import dev.tape.engine.ingest.MessageSource;
import dev.tape.engine.ingest.itch.Itch50Decoder;
import dev.tape.engine.ingest.itch.Itch50MessageSource;
import dev.tape.engine.ingest.itch.ItchSymbolFilter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Binary ITCH against text LOBSTER, on the same machine, in the same units.
 *
 * <p>Four measurements, each reported by JMH as ops/s where one op is one message or one frame --
 * {@link OperationsPerInvocation} does the division, so the printed number is the rate and needs no
 * arithmetic afterwards. The unit differs between benchmarks and is stated on each one, because
 * "messages per second" means something different when 99.97% of the tape is being thrown away.
 *
 * <h2>What is being compared</h2>
 *
 * <ul>
 *   <li>{@link #decodeEveryMessageOfEverySymbol} -- 24,416,824 ITCH messages fully decoded. This is
 *       the number that lines up against LOBSTER's, message for message.
 *   <li>{@link #scanEveryFrameKeepingOneSymbol} -- the same 25,740,641 frames with a filter for one
 *       symbol, so 25.7 million are read and 8,897 are decoded. The unit is <b>frames scanned</b>
 *       per second, which is the rate that decides how long a day takes when you want one name.
 *   <li>{@link #normaliseOneSymbolIntoBookEvents} -- the same scan, plus order-reference enrichment
 *       and replace expansion: everything between the file and {@code OrderBook.apply}.
 *   <li>{@link #parseLobsterCsv} -- 400,391 rows of LOBSTER CSV through the same
 *       {@link MessageSource} interface.
 * </ul>
 *
 * <h2>Why the comparison is fair, and where it is not</h2>
 *
 * <p>Both paths are measured end to end from bytes on disk to fields a caller can read, through the
 * same interface, on the same hardware, in the same JVM. Neither is given a head start: the ITCH
 * file is mapped in trial setup and the LOBSTER file is opened fresh per invocation, which if
 * anything charges LOBSTER for an open it would only pay once.
 *
 * <p>What the comparison cannot do is separate the format from the implementation. ITCH is binary
 * with fixed offsets and LOBSTER is decimal text, and no reader of a text format can avoid parsing
 * digits. So the gap here is mostly the formats and only partly the code -- which is the honest
 * reading, and it is why the LOBSTER path is not being called slow. It is doing more work because
 * its input demands more work.
 *
 * <p>The two files are also different days of different instruments, which does not matter for a
 * rate but does mean this is not a like-for-like comparison of the same data in two encodings. No
 * such pair exists: NASDAQ's oldest ITCH 5.0 sample is 2018 and LOBSTER's free sample is 2012.
 *
 * <h2>Running it</h2>
 *
 * <pre>
 *   scripts/fetch-data.sh          # LOBSTER AAPL 2012-06-21
 *   scripts/fetch-itch.sh          # NASDAQ ITCH 5.0 2019-12-30, SHA-256 pinned
 *   ./gradlew jmh -Pjmh.include=ItchParseBenchmark
 *   ./gradlew jmh -Pjmh.include=ItchParseBenchmark -Pjmh.profilers=gc   # allocations per op
 * </pre>
 *
 * <p>Missing input is a hard failure rather than a fallback to a smaller fixture. A benchmark that
 * quietly measured a 274 KB test slice instead of an 821 MB file would report a number that is real
 * and a claim that is not.
 *
 * <h2>Reading {@code gc.alloc.rate.norm}</h2>
 *
 * <p>The ITCH benchmarks report a small non-zero figure -- 0.024, 0.023 and 0.130 B/op -- and it is
 * <b>not</b> a per-message allocation. It is each invocation's fixed setup, which JMH divides across
 * that invocation's millions of operations:
 *
 * <ul>
 *   <li>A fresh {@link ItchSymbolFilter} is a {@code boolean[65536]} and a {@code long[65536]}:
 *       589,824 bytes. Over 24,416,824 messages that is 0.02416 B/op; over 25,740,641 frames,
 *       0.02291.
 *   <li>{@link #normaliseOneSymbolIntoBookEvents} also builds a fresh {@code ItchOrderIndex}, whose
 *       four arrays at the default 131,072 slots are 2,752,512 bytes. 3,342,336 total over
 *       25,740,641 frames is 0.12985 B/op.
 * </ul>
 *
 * <p>Each matches the measured value to the last printed digit, so nothing is left over to be a
 * per-message allocation. The state is built per invocation on purpose -- reusing a warm filter and
 * a populated order index across invocations would measure a different starting book every time --
 * and {@code ItchAllocationTest} measures the loop alone, where the number is exactly zero.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class ItchParseBenchmark {

    private static final Path REPO = Path.of("..", "..").normalize();
    private static final Path ITCH = REPO.resolve("data/raw/itch/2019-12-30.itch50");
    private static final Path LOBSTER =
            REPO.resolve("data/raw/nasdaq/AAPL/2012-06-21/AAPL_2012-06-21_34200000_57600000_message_10.csv");

    /**
     * Frames in the pinned ITCH sample. Every frame, including the 8,906 Stock Directory entries and
     * the 1,314,911 message types this decoder does not read.
     */
    private static final int ITCH_FRAMES = 25_740_641;

    /** Of those, the ones this decoder decodes: S, A, F, E, C, X, D, U, P. */
    private static final int ITCH_MESSAGES = 24_416_824;

    /** Rows in the pinned LOBSTER sample. */
    private static final int LOBSTER_ROWS = 400_391;

    /** Filtered to one symbol. HYG, so the benchmark and the book test follow the same name. */
    private static final String SYMBOL = "HYG";

    private MappedItchFile itch;

    @Setup(Level.Trial)
    public void map() {
        require(ITCH, "scripts/fetch-itch.sh");
        require(LOBSTER, "scripts/fetch-data.sh");
        itch = new MappedItchFile(ITCH);

        // The rates below are computed from these constants, so a sample that had drifted would
        // produce a wrong number rather than a failure. Check it once, here.
        Itch50Decoder decoder = new Itch50Decoder(itch.buffer(), new ItchSymbolFilter());
        while (decoder.next()) {
            // counted below
        }
        expect("frames", decoder.framesRead(), ITCH_FRAMES);
        expect("decoded messages", decoder.messagesDecoded(), ITCH_MESSAGES);

        long rows = 0;
        try (MessageSource lobster = new LobsterMessageSource(LOBSTER)) {
            while (lobster.next()) {
                rows++;
            }
        }
        expect("LOBSTER rows", rows, LOBSTER_ROWS);
    }

    @TearDown(Level.Trial)
    public void unmap() {
        itch.close();
    }

    /**
     * Every message of every symbol on the tape, fully decoded.
     *
     * <p>Reported in <b>messages per second</b>, and the one to hold next to
     * {@link #parseLobsterCsv}.
     */
    @Benchmark
    @OperationsPerInvocation(ITCH_MESSAGES)
    public void decodeEveryMessageOfEverySymbol(Blackhole blackhole) {
        Itch50Decoder decoder = new Itch50Decoder(itch.buffer(), new ItchSymbolFilter());
        while (decoder.next()) {
            // Consume the fields, or the whole decode is dead code the JIT is entitled to delete.
            blackhole.consume(decoder.timestampNanos());
            blackhole.consume(decoder.orderRef());
            blackhole.consume(decoder.priceTicks());
            blackhole.consume(decoder.shares());
        }
        blackhole.consume(decoder.messagesDecoded());
    }

    /**
     * The same tape with a filter for one symbol.
     *
     * <p>Reported in <b>frames scanned per second</b>. Only 8,897 of the 25,740,641 are decoded; the
     * rest are rejected on a two-byte read of the stock locate and skipped by their length prefix.
     * The distance between this and {@link #decodeEveryMessageOfEverySymbol} is what filtering
     * before allocation buys.
     */
    @Benchmark
    @OperationsPerInvocation(ITCH_FRAMES)
    public void scanEveryFrameKeepingOneSymbol(Blackhole blackhole) {
        Itch50Decoder decoder = new Itch50Decoder(itch.buffer(), new ItchSymbolFilter(SYMBOL));
        while (decoder.next()) {
            blackhole.consume(decoder.timestampNanos());
            blackhole.consume(decoder.orderRef());
            blackhole.consume(decoder.priceTicks());
            blackhole.consume(decoder.shares());
        }
        blackhole.consume(decoder.messagesDecoded());
    }

    /**
     * The whole path a book consumer uses: scan, filter, decode, enrich, normalise.
     *
     * <p>Reported in <b>frames scanned per second</b>, the same unit as
     * {@link #scanEveryFrameKeepingOneSymbol}, so the difference between the two is the cost of the
     * order index and the replace expansion and nothing else.
     */
    @Benchmark
    @OperationsPerInvocation(ITCH_FRAMES)
    public void normaliseOneSymbolIntoBookEvents(Blackhole blackhole) {
        try (MessageSource source = new Itch50MessageSource(itch.buffer(), new ItchSymbolFilter(SYMBOL))) {
            while (source.next()) {
                blackhole.consume(source.timestampNanos());
                blackhole.consume(source.orderId());
                blackhole.consume(source.priceTicks());
                blackhole.consume(source.shares());
                blackhole.consume(source.side());
            }
            blackhole.consume(source.seq());
        }
    }

    /**
     * The LOBSTER CSV path, through the same interface.
     *
     * <p>Reported in <b>rows per second</b>, which is messages per second for this format -- LOBSTER
     * has already filtered to one symbol, so every row is wanted.
     */
    @Benchmark
    @OperationsPerInvocation(LOBSTER_ROWS)
    public void parseLobsterCsv(Blackhole blackhole) {
        try (MessageSource source = new LobsterMessageSource(LOBSTER)) {
            while (source.next()) {
                blackhole.consume(source.timestampNanos());
                blackhole.consume(source.orderId());
                blackhole.consume(source.priceTicks());
                blackhole.consume(source.shares());
                blackhole.consume(source.side());
            }
            blackhole.consume(source.seq());
        }
    }

    private static void require(Path path, String script) {
        if (!Files.isReadable(path)) {
            throw new IllegalStateException("missing " + path.toAbsolutePath() + " -- run " + script + " first."
                    + " This benchmark will not substitute a smaller fixture: a rate measured"
                    + " on a test slice is not a rate for the file it claims to be about.");
        }
    }

    private static void expect(String what, long actual, long wanted) {
        if (actual != wanted) {
            throw new IllegalStateException("expected " + wanted + " " + what + " but the sample has " + actual
                    + "; update the constant or every rate this benchmark prints is scaled wrong");
        }
    }
}
