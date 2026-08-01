package dev.tape.engine.adapter;

import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Streams a LOBSTER message CSV into {@link MarketMessage}s, one row at a time.
 *
 * <p>The file is read lazily: a row is decoded only when the consumer pulls it, and no more than
 * one line is held at a time, so a full trading day (400k+ rows, 16 MB) costs constant memory.
 * Nothing is buffered into a collection.
 *
 * <p>The returned stream holds an open file handle and <b>must</b> be closed. Use it in a
 * try-with-resources:
 *
 * <pre>{@code
 * try (Stream<MarketMessage> messages = LobsterMessageReader.stream(path)) {
 *     messages.limit(1000).forEach(...);
 * }
 * }</pre>
 *
 * <p>Malformed input is never skipped. A row that cannot be decoded throws {@link
 * MalformedMessageException} naming the file and the 1-based row, because in reconstruction a
 * dropped event is data corruption rather than something to warn about (see {@code AGENTS.md} §5).
 *
 * <p>This is an adapter: it does I/O, and it is the only place that knows LOBSTER's text encoding.
 * Everything it produces is pure data.
 */
public final class LobsterMessageReader {

    /** LOBSTER message files have exactly six columns. */
    private static final int FIELD_COUNT = 6;

    /** Nanosecond timestamps mean at most nine fractional digits are representable. */
    private static final int NANOS_DIGITS = 9;

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private LobsterMessageReader() {}

    /**
     * Opens {@code csv} and returns a lazy, ordered, sequential stream of its rows.
     *
     * <p>Rows are numbered from 1 in file order and that number becomes {@link
     * MarketMessage#seq()}; LOBSTER supplies no sequence number of its own.
     *
     * @throws IOException if the file cannot be opened. Failures encountered <em>during</em>
     *     traversal surface as {@link UncheckedIOException} instead, since {@link Stream} cannot
     *     throw checked exceptions.
     */
    public static Stream<MarketMessage> stream(Path csv) throws IOException {
        Objects.requireNonNull(csv, "csv");
        // US-ASCII: LOBSTER writes digits, commas, minus signs and periods only. A stray non-ASCII
        // byte decodes to U+FFFD, which then fails to parse loudly rather than being reinterpreted.
        BufferedReader reader = Files.newBufferedReader(csv, StandardCharsets.US_ASCII);
        try {
            return StreamSupport.stream(new RowSpliterator(reader, csv), false).onClose(() -> {
                try {
                    reader.close();
                } catch (IOException e) {
                    throw new UncheckedIOException("failed to close " + csv, e);
                }
            });
        } catch (RuntimeException e) {
            closeQuietly(reader, e);
            throw e;
        }
    }

    /**
     * Closes {@code reader} while an exception is already propagating, attaching any secondary
     * failure to it. Nothing is swallowed: the close failure becomes a suppressed exception.
     */
    private static void closeQuietly(BufferedReader reader, Throwable primary) {
        try {
            reader.close();
        } catch (IOException closeFailure) {
            primary.addSuppressed(closeFailure);
        }
    }

    /**
     * Pulls one line per {@code tryAdvance}. Reports an unknown size and refuses to split, so the
     * stream cannot silently become parallel and reorder a file whose order is its only sequencing.
     */
    private static final class RowSpliterator extends Spliterators.AbstractSpliterator<MarketMessage> {

        private final BufferedReader reader;
        private final Path source;
        private long row;

        RowSpliterator(BufferedReader reader, Path source) {
            super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL | Spliterator.IMMUTABLE);
            this.reader = reader;
            this.source = source;
        }

        @Override
        public boolean tryAdvance(Consumer<? super MarketMessage> action) {
            Objects.requireNonNull(action, "action");
            String line;
            try {
                line = reader.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException("failed reading " + source + " at row " + (row + 1), e);
            }
            if (line == null) {
                return false;
            }
            row++;
            action.accept(parse(line, row, source));
            return true;
        }

        /** Order is the only sequencing LOBSTER gives us, so this stream is never split. */
        @Override
        public Spliterator<MarketMessage> trySplit() {
            return null;
        }
    }

    /**
     * Decodes one CSV line. Package-private so the parsing rules can be tested directly, without a
     * file.
     */
    static MarketMessage parse(String line, long seq, Path source) {
        int[] bounds = new int[FIELD_COUNT + 1];
        bounds[0] = -1;
        int found = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == ',') {
                found++;
                if (found >= FIELD_COUNT) {
                    throw malformed(source, seq, line, "expected " + FIELD_COUNT + " fields, found more");
                }
                bounds[found] = i;
            }
        }
        if (found != FIELD_COUNT - 1) {
            throw malformed(source, seq, line, "expected " + FIELD_COUNT + " fields, found " + (found + 1));
        }
        bounds[FIELD_COUNT] = line.length();

        long timestampNanos = parseNanos(line, bounds[0] + 1, bounds[1], seq, source);
        int typeCode = (int) parseLong(line, bounds[1] + 1, bounds[2], "event type", seq, source);
        long orderId = parseLong(line, bounds[2] + 1, bounds[3], "order id", seq, source);
        long sharesValue = parseLong(line, bounds[3] + 1, bounds[4], "shares", seq, source);
        long priceTicks = parseLong(line, bounds[4] + 1, bounds[5], "price", seq, source);
        int direction = (int) parseLong(line, bounds[5] + 1, bounds[6], "direction", seq, source);

        if (sharesValue > Integer.MAX_VALUE) {
            throw malformed(source, seq, line, "shares does not fit in an int: " + sharesValue);
        }

        try {
            return new MarketMessage(
                    seq,
                    timestampNanos,
                    EventType.ofCode(typeCode),
                    orderId,
                    (int) sharesValue,
                    priceTicks,
                    Side.ofDirection(direction));
        } catch (IllegalArgumentException e) {
            throw malformed(source, seq, line, e.getMessage());
        }
    }

    /**
     * Converts LOBSTER's "seconds after midnight" to nanoseconds after midnight, exactly.
     *
     * <p>The fractional part has a <em>variable</em> length because trailing zeros are stripped:
     * {@code 34200.00426064} is 34200.004260640 seconds, not 34200.000426064. It is therefore
     * right-padded to nine digits before being added. Parsing this as a {@code double} and scaling
     * would not reliably round-trip the decimal digits, so both halves are parsed as integers and
     * no floating point is involved.
     */
    private static long parseNanos(String line, int from, int to, long seq, Path source) {
        int dot = -1;
        for (int i = from; i < to; i++) {
            if (line.charAt(i) == '.') {
                dot = i;
                break;
            }
        }
        int wholeEnd = dot < 0 ? to : dot;
        long seconds = parseLong(line, from, wholeEnd, "time (seconds)", seq, source);
        if (seconds < 0) {
            throw malformed(source, seq, line, "negative time: " + seconds);
        }

        long nanos = 0;
        if (dot >= 0) {
            int digits = to - dot - 1;
            if (digits == 0) {
                throw malformed(source, seq, line, "time has a decimal point but no fractional digits");
            }
            if (digits > NANOS_DIGITS) {
                throw malformed(
                        source,
                        seq,
                        line,
                        "time has " + digits + " fractional digits; at most " + NANOS_DIGITS
                                + " are representable in nanoseconds");
            }
            long fraction = parseLong(line, dot + 1, to, "time (fraction)", seq, source);
            if (fraction < 0) {
                throw malformed(source, seq, line, "negative fractional seconds");
            }
            // Right-pad to exactly nine digits: ".00426064" (8) means 004260640 ns.
            for (int i = digits; i < NANOS_DIGITS; i++) {
                fraction *= 10;
            }
            nanos = fraction;
        }

        try {
            return Math.addExact(Math.multiplyExact(seconds, NANOS_PER_SECOND), nanos);
        } catch (ArithmeticException e) {
            throw malformed(source, seq, line, "time overflows a long nanosecond count");
        }
    }

    /**
     * Parses a signed integer from {@code [from, to)} without allocating a substring.
     *
     * <p>Hand-rolled rather than {@code Long.parseLong(line.substring(...))} because this runs once
     * per field over hundreds of thousands of rows, and because it lets the error message carry the
     * field name, row number and file.
     */
    private static long parseLong(String line, int from, int to, String field, long seq, Path source) {
        if (from >= to) {
            throw malformed(source, seq, line, "empty " + field + " field");
        }
        int i = from;
        boolean negative = false;
        char first = line.charAt(i);
        if (first == '-' || first == '+') {
            negative = first == '-';
            i++;
            if (i >= to) {
                throw malformed(source, seq, line, field + " is just a sign");
            }
        }
        long value = 0;
        for (; i < to; i++) {
            char c = line.charAt(i);
            if (c < '0' || c > '9') {
                throw malformed(source, seq, line, "non-numeric character '" + c + "' in " + field);
            }
            try {
                value = Math.addExact(Math.multiplyExact(value, 10), c - '0');
            } catch (ArithmeticException e) {
                throw malformed(source, seq, line, field + " overflows a long");
            }
        }
        return negative ? -value : value;
    }

    private static MalformedMessageException malformed(Path source, long seq, String line, String why) {
        return new MalformedMessageException(source, seq, line, why);
    }
}
