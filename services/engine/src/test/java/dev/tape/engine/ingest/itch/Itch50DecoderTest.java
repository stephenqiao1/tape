package dev.tape.engine.ingest.itch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * The parts of the decoder that real data cannot exercise on demand.
 *
 * <p>{@code Itch50GoldenTest} covers the field layout against 803 real messages. This covers the
 * boundaries: a timestamp at the top of its range, a frame whose length contradicts its type, a
 * buffer in the wrong byte order, and the symbol filter's behaviour -- all of which need bytes
 * constructed on purpose.
 */
class Itch50DecoderTest {

    /** Builds one framed message: 2-byte length, then the body. */
    private static ByteBuffer frame(byte[]... bodies) {
        int total = 0;
        for (byte[] body : bodies) {
            total += Itch50.FRAME_LENGTH_BYTES + body.length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN);
        for (byte[] body : bodies) {
            buffer.putShort((short) body.length);
            buffer.put(body);
        }
        return buffer.flip();
    }

    private static byte[] header(byte type, int locate, long timestampNanos, int bodyLength) {
        byte[] body = new byte[bodyLength];
        ByteBuffer out = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
        out.put(type);
        out.putShort((short) locate);
        out.putShort((short) 0); // tracking
        out.putInt((int) (timestampNanos >>> 16));
        out.putShort((short) (timestampNanos & 0xFFFF));
        return body;
    }

    private static byte[] addOrder(int locate, long timestampNanos, long orderRef, byte side, int shares, long price) {
        byte[] body = header(Itch50.ADD_ORDER, locate, timestampNanos, Itch50.LENGTH_ADD_ORDER);
        ByteBuffer out = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
        out.position(Itch50.OFFSET_ORDER_REF);
        out.putLong(orderRef);
        out.put(side);
        out.putInt(shares);
        out.put("TEST    ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        out.putInt((int) price);
        return body;
    }

    private static byte[] directory(int locate, String symbol) {
        byte[] body = header(Itch50.STOCK_DIRECTORY, locate, 0, Itch50.LENGTH_STOCK_DIRECTORY);
        ByteBuffer out = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
        out.position(Itch50.OFFSET_DIRECTORY_STOCK);
        out.put(String.format("%-8s", symbol).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return body;
    }

    // --- the 48-bit timestamp ---------------------------------------------------------

    /**
     * Every boundary of the 48-bit field, including the one that bites half of all real messages.
     *
     * <p>The low-half case is not theoretical: 52% of frames in the golden slice have the top bit
     * of their low 16 bits set, so a decoder missing that mask is wrong more often than it is
     * right -- while still producing timestamps that are the correct order of magnitude.
     */
    @Test
    void readsTheFullUnsignedRangeOfTheSixByteTimestamp() {
        long[] cases = {
            0L,
            1L,
            0x7FFFL, // low half just below its sign bit
            0x8000L, // low half at its sign bit -- the common trap
            0xFFFFL, // low half all ones
            14_400_000_724_386L, // the real 04:00:00.000724 from the golden slice
            86_399_999_999_999L, // one nanosecond before midnight
            (1L << 47) - 1, // high half's own sign bit, unreachable intraday but in range
            (1L << 48) - 1, // the largest value the field can hold
        };

        for (long expected : cases) {
            Itch50Decoder decoder =
                    new Itch50Decoder(frame(addOrder(1, expected, 7L, Itch50.SIDE_BUY, 100, 1_000L)), everything());

            assertThat(decoder.next()).isTrue();
            assertThat(decoder.timestampNanos())
                    .as("timestamp 0x%012X must round-trip", expected)
                    .isEqualTo(expected);
        }
    }

    /** A timestamp is never negative, whatever the bytes. The whole point of the masking. */
    @Test
    void neverProducesANegativeTimestamp() {
        Itch50Decoder decoder =
                new Itch50Decoder(frame(addOrder(1, (1L << 48) - 1, 7L, Itch50.SIDE_SELL, 1, 1L)), everything());

        assertThat(decoder.next()).isTrue();
        assertThat(decoder.timestampNanos()).isNotNegative();
    }

    // --- prices ------------------------------------------------------------------------

    /**
     * The price field is unsigned 32-bit, which an {@code int} cannot hold.
     *
     * <p>$400,000 is not hypothetical -- Berkshire Hathaway A trades there -- and read as a signed
     * int it comes out negative, which the book would then try to insert as a price level.
     */
    @Test
    void readsAPriceAboveTheSignedIntegerCeiling() {
        long fourHundredThousandDollars = 4_000_000_000L; // $400,000.0000 in 1/10000 dollar

        Itch50Decoder decoder = new Itch50Decoder(
                frame(addOrder(1, 1_000L, 7L, Itch50.SIDE_BUY, 1, fourHundredThousandDollars)), everything());

        assertThat(decoder.next()).isTrue();
        assertThat(decoder.priceTicks()).isEqualTo(fourHundredThousandDollars);
    }

    // --- framing -----------------------------------------------------------------------

    /**
     * A length that contradicts its own type means alignment is lost, and that has to surface.
     *
     * <p>The only structure in an ITCH file is the length prefix. A decoder that shrugged and
     * carried on would resume mid-message and produce order references, prices and sizes that are
     * all in range and all fiction -- which is exactly the failure this repository exists to
     * prevent.
     */
    @Test
    void refusesAFrameWhoseLengthContradictsItsType() {
        byte[] truncated = new byte[Itch50.LENGTH_ADD_ORDER - 4];
        System.arraycopy(addOrder(1, 1_000L, 7L, Itch50.SIDE_BUY, 1, 1L), 0, truncated, 0, truncated.length);

        Itch50Decoder decoder = new Itch50Decoder(frame(truncated), everything());

        assertThatThrownBy(decoder::next)
                .isInstanceOf(ItchFormatException.class)
                .hasMessageContaining("lost frame alignment");
    }

    @Test
    void stopsCleanlyAtAFrameThatRunsPastTheEnd() {
        ByteBuffer complete = frame(addOrder(1, 1_000L, 7L, Itch50.SIDE_BUY, 1, 1L));
        // The whole frame, minus its last three bytes.
        ByteBuffer torn = ByteBuffer.allocate(complete.remaining() - 3).order(ByteOrder.BIG_ENDIAN);
        byte[] all = new byte[complete.remaining()];
        complete.get(all);
        torn.put(all, 0, torn.capacity()).flip();

        Itch50Decoder decoder = new Itch50Decoder(torn, everything());

        assertThat(decoder.next())
                .as("a partial trailing frame is the end of the stream")
                .isFalse();
    }

    @Test
    void refusesALittleEndianBuffer() {
        ByteBuffer wrongWayRound =
                frame(addOrder(1, 1_000L, 7L, Itch50.SIDE_BUY, 1, 1L)).order(ByteOrder.LITTLE_ENDIAN);

        assertThatThrownBy(() -> new Itch50Decoder(wrongWayRound, everything()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("big-endian");
    }

    // --- the symbol filter --------------------------------------------------------------

    /**
     * The filter admits by stock locate, which every message type carries.
     *
     * <p>A symbol-based filter could not do this at all: an execute, cancel or delete has no symbol
     * field, so the only thing available to filter them on is the locate the directory assigned.
     */
    @Test
    void admitsOnlyTheWantedSymbolAndSkipsTheRestUndecoded() {
        ByteBuffer stream = frame(
                directory(10, "WANTED"),
                directory(20, "OTHER"),
                addOrder(20, 1_000L, 1L, Itch50.SIDE_BUY, 100, 1_000L),
                addOrder(10, 2_000L, 2L, Itch50.SIDE_SELL, 200, 2_000L),
                addOrder(20, 3_000L, 3L, Itch50.SIDE_BUY, 300, 3_000L));

        Itch50Decoder decoder = new Itch50Decoder(stream, new ItchSymbolFilter("WANTED"));

        assertThat(decoder.next()).isTrue();
        assertThat(decoder.orderRef()).isEqualTo(2L);
        assertThat(decoder.shares()).isEqualTo(200);
        assertThat(decoder.next()).isFalse();

        assertThat(decoder.messagesDecoded()).isEqualTo(1);
        assertThat(decoder.messagesFiltered())
                .as("two adds belonged to the other symbol")
                .isEqualTo(2);
        // Five frames: two directory entries and three adds.
        assertThat(decoder.framesRead()).isEqualTo(5);
    }

    /** A message type this decoder does not read is skipped by length and counted, not guessed at. */
    @Test
    void skipsAndCountsUnhandledMessageTypes() {
        byte[] crossTrade = header((byte) 'Q', 1, 1_000L, 40);
        ByteBuffer stream = frame(crossTrade, addOrder(1, 2_000L, 1L, Itch50.SIDE_BUY, 100, 1_000L));

        Itch50Decoder decoder = new Itch50Decoder(stream, everything());

        assertThat(decoder.next()).isTrue();
        assertThat((char) decoder.messageType()).isEqualTo('A');
        assertThat(decoder.messagesSkippedUnknownType()).isEqualTo(1);
    }

    /** An empty filter means everything, which is what a raw-decode benchmark wants. */
    @Test
    void anEmptyFilterAdmitsEverySymbol() {
        ByteBuffer stream = frame(
                directory(10, "AAA"),
                addOrder(10, 1_000L, 1L, Itch50.SIDE_BUY, 100, 1_000L),
                addOrder(99, 2_000L, 2L, Itch50.SIDE_BUY, 100, 1_000L));

        Itch50Decoder decoder = new Itch50Decoder(stream, everything());

        assertThat(decoder.next()).isTrue();
        assertThat(decoder.next())
                .as("even a locate no directory message defined")
                .isTrue();
        assertThat(decoder.messagesFiltered()).isZero();
    }

    // --- symbol packing -------------------------------------------------------------------

    @Test
    void packsSymbolsTheWayTheWireDoes() {
        assertThat(ItchSymbolFilter.decode(ItchSymbolFilter.encode("AAPL"))).isEqualTo("AAPL");
        assertThat(ItchSymbolFilter.decode(ItchSymbolFilter.encode("A"))).isEqualTo("A");
        assertThat(ItchSymbolFilter.decode(ItchSymbolFilter.encode("BRK.A"))).isEqualTo("BRK.A");
        // Eight characters is the maximum the field holds.
        assertThat(ItchSymbolFilter.decode(ItchSymbolFilter.encode("ABCDEFGH"))).isEqualTo("ABCDEFGH");
        // Right-padded on the wire, so a short symbol and its padded form are the same value.
        assertThat(ItchSymbolFilter.encode("AAPL")).isEqualTo(ItchSymbolFilter.encode("AAPL    "));
    }

    /** Truncating a too-long symbol would match a different instrument -- a wrong answer. */
    @Test
    void refusesASymbolThatCannotAppearOnTheWire() {
        assertThatThrownBy(() -> ItchSymbolFilter.encode("TOOLONGSYMBOL")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ItchSymbolFilter.encode("")).isInstanceOf(IllegalArgumentException.class);
    }

    private static ItchSymbolFilter everything() {
        return new ItchSymbolFilter();
    }
}
