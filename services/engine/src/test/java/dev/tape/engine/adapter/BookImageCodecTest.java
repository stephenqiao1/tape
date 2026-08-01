package dev.tape.engine.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tape.engine.book.BookImage;
import dev.tape.engine.book.OrderBook;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The snapshot wire format: it must round trip exactly, and refuse anything it does not know. */
class BookImageCodecTest {

    private long seq;

    private MarketMessage msg(EventType type, long orderId, int shares, long priceTicks, Side side) {
        return new MarketMessage(++seq, seq, type, orderId, shares, priceTicks, side);
    }

    private OrderBook populated() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.BUY, 5_853_000L, 500);
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 1L, 100, 5_853_000L, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 2L, 200, 5_852_900L, Side.BUY));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 3L, 300, 5_859_000L, Side.SELL));
        book.apply(msg(EventType.NEW_LIMIT_ORDER, 4L, 400, 5_859_100L, Side.SELL));
        book.apply(msg(EventType.VISIBLE_EXECUTION, 1L, 40, 5_853_000L, Side.BUY));
        return book;
    }

    @Test
    void roundTripsABookExactly() {
        OrderBook original = populated();

        BookImage decoded = BookImageCodec.decode(BookImageCodec.encode(original.image()));

        assertThat(decoded).isEqualTo(original.image());
    }

    @Test
    void aRestoredBookImagesIdenticallyToTheOneItCameFrom() {
        OrderBook original = populated();

        OrderBook restored = OrderBook.restore(BookImageCodec.decode(BookImageCodec.encode(original.image())));

        assertThat(BookImageCodec.encode(restored.image())).isEqualTo(BookImageCodec.encode(original.image()));
        assertThat(restored.restingOrderCount()).isEqualTo(original.restingOrderCount());
        assertThat(restored.totalShares(Side.BUY)).isEqualTo(original.totalShares(Side.BUY));
        // Queue order survives: the pool seeded first still sits ahead of order 1.
        assertThat(restored.image().bids().get(0).orders())
                .extracting(BookImage.Order::orderId)
                .containsExactly(-1L, 1L);
    }

    @Test
    void aRestoredBookKeepsMintingTheSameSyntheticIds() {
        OrderBook original = populated();
        OrderBook restored = OrderBook.restore(original.image());

        original.seedLevel(Side.BUY, 5_852_000L, 10);
        restored.seedLevel(Side.BUY, 5_852_000L, 10);

        // If the counter restarted, the two books would disagree on the pool's id and
        // stop being byte-comparable from here on -- which is exactly what a seek relies on.
        assertThat(BookImageCodec.encode(restored.image())).isEqualTo(BookImageCodec.encode(original.image()));
    }

    @Test
    void encodingIsDeterministic() {
        assertThat(BookImageCodec.encode(populated().image()))
                .isEqualTo(BookImageCodec.encode(populated().image()));
    }

    @Test
    void encodesAnEmptyBookCompactly() {
        byte[] bytes = BookImageCodec.encode(new OrderBook().image());

        assertThat(BookImageCodec.decode(bytes).bids()).isEmpty();
        assertThat(BookImageCodec.decode(bytes).asks()).isEmpty();
        assertThat(bytes).hasSizeLessThan(16);
    }

    @Test
    void keepsARealisticBookWellUnderAKilobyte() {
        // A windowed book holds about ten levels a side; this is what a stored snapshot costs.
        assertThat(BookImageCodec.encode(populated().image())).hasSizeLessThan(1024);
    }

    @Test
    void carriesTheUnmatchedReductionTally() {
        OrderBook book = new OrderBook();
        book.seedLevel(Side.BUY, 5_853_000L, 500);
        book.apply(msg(EventType.DELETE, 999L, 100, 5_853_000L, Side.BUY));

        BookImage decoded = BookImageCodec.decode(BookImageCodec.encode(book.image()));

        assertThat(decoded.unmatchedReductions()).isEqualTo(1L);
        assertThat(OrderBook.restore(decoded).unmatchedReductions()).isEqualTo(1L);
    }

    @Test
    void rejectsBytesThatAreNotABookImage() {
        assertThatThrownBy(() ->
                        BookImageCodec.decode("not a book at all".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bad magic");
    }

    @Test
    void rejectsAnUnknownFormatVersionRatherThanGuessing() {
        byte[] bytes = BookImageCodec.encode(populated().image());
        bytes[6] = 99; // the version byte, straight after the magic

        assertThatThrownBy(() -> BookImageCodec.decode(bytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported book image version 99");
    }

    @Test
    void rejectsATruncatedImage() {
        byte[] bytes = BookImageCodec.encode(populated().image());
        byte[] truncated = java.util.Arrays.copyOf(bytes, bytes.length - 3);

        assertThatThrownBy(() -> BookImageCodec.decode(truncated)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTrailingRubbish() {
        byte[] bytes = BookImageCodec.encode(populated().image());
        byte[] padded = java.util.Arrays.copyOf(bytes, bytes.length + 2);

        assertThatThrownBy(() -> BookImageCodec.decode(padded))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trailing bytes");
    }

    @Test
    void refusesToRestoreACrossedImage() {
        BookImage crossed = new BookImage(
                List.of(new BookImage.Level(5_860_000L, List.of(new BookImage.Order(1L, 10)))),
                List.of(new BookImage.Level(5_850_000L, List.of(new BookImage.Order(2L, 10)))),
                0L,
                -1L);

        assertThatThrownBy(() -> OrderBook.restore(crossed)).hasMessageContaining("crossed");
    }
}
