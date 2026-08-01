package dev.tape.engine.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pins LOBSTER's direction convention: {@code 1} is a buy limit order, {@code -1} is a sell. */
class SideTest {

    @Test
    void mapsPositiveOneToBuyAndNegativeOneToSell() {
        assertThat(Side.ofDirection(1)).isEqualTo(Side.BUY);
        assertThat(Side.ofDirection(-1)).isEqualTo(Side.SELL);
    }

    @Test
    void directionRoundTrips() {
        for (Side side : Side.values()) {
            assertThat(Side.ofDirection(side.direction())).isEqualTo(side);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, -2, Integer.MIN_VALUE})
    void rejectsAnythingOtherThanPlusOrMinusOne(int direction) {
        assertThatThrownBy(() -> Side.ofDirection(direction))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown LOBSTER direction");
    }
}
