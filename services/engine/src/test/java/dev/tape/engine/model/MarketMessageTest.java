package dev.tape.engine.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * The record's invariants -- deliberately few, because LOBSTER overloads columns per event type.
 */
class MarketMessageTest {

    private static MarketMessage message(long seq, long nanos, long orderId, int shares, long priceTicks) {
        return new MarketMessage(seq, nanos, EventType.NEW_LIMIT_ORDER, orderId, shares, priceTicks, Side.BUY);
    }

    @Test
    void keepsEveryFieldExactly() {
        MarketMessage m = new MarketMessage(
                1L, 34_200_004_241_176L, EventType.NEW_LIMIT_ORDER, 16_113_575L, 18, 5_853_300L, Side.BUY);

        assertThat(m.seq()).isEqualTo(1L);
        assertThat(m.timestampNanos()).isEqualTo(34_200_004_241_176L);
        assertThat(m.type()).isEqualTo(EventType.NEW_LIMIT_ORDER);
        assertThat(m.orderId()).isEqualTo(16_113_575L);
        assertThat(m.shares()).isEqualTo(18);
        assertThat(m.priceTicks()).isEqualTo(5_853_300L);
        assertThat(m.side()).isEqualTo(Side.BUY);
    }

    /** Halts carry a negative price sub-code, so price must not be constrained. */
    @Test
    void allowsNegativePriceForHaltSubCodes() {
        MarketMessage halt = new MarketMessage(1L, 0L, EventType.TRADING_HALT, 0L, 0, -1L, Side.SELL);

        assertThat(halt.priceTicks()).isEqualTo(-1L);
    }

    /** Hidden executions carry order id 0; zero shares occur on halts. */
    @Test
    void allowsZeroOrderIdAndZeroShares() {
        assertThat(message(1L, 0L, 0L, 0, 5_853_300L).orderId()).isZero();
        assertThat(message(1L, 0L, 0L, 0, 5_853_300L).shares()).isZero();
    }

    @Test
    void rejectsSequenceNumbersBelowOne() {
        assertThatThrownBy(() -> message(0L, 0L, 1L, 1, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("seq is 1-based");
    }

    @Test
    void rejectsNegativeTimestamp() {
        assertThatThrownBy(() -> message(1L, -1L, 1L, 1, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timestampNanos");
    }

    @Test
    void rejectsNegativeShares() {
        assertThatThrownBy(() -> message(1L, 0L, 1L, -1, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shares");
    }

    @Test
    void rejectsNegativeOrderId() {
        assertThatThrownBy(() -> message(1L, 0L, -1L, 1, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("orderId");
    }

    @Test
    void rejectsNullTypeAndSide() {
        assertThatNullPointerException()
                .isThrownBy(() -> new MarketMessage(1L, 0L, null, 1L, 1, 1L, Side.BUY))
                .withMessageContaining("type");
        assertThatNullPointerException()
                .isThrownBy(() -> new MarketMessage(1L, 0L, EventType.DELETE, 1L, 1, 1L, null))
                .withMessageContaining("side");
    }

    @Test
    void valueEqualityHoldsForIdenticalFields() {
        assertThat(message(1L, 5L, 7L, 3, 11L)).isEqualTo(message(1L, 5L, 7L, 3, 11L));
        assertThat(message(1L, 5L, 7L, 3, 11L)).isNotEqualTo(message(2L, 5L, 7L, 3, 11L));
    }
}
