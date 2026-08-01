package dev.tape.engine.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pins the code-to-constant mapping.
 *
 * <p>Worth testing directly rather than only through the parser: a transposed pair here would
 * silently turn every cancellation into a deletion, and the book would still reconstruct -- just
 * wrongly.
 */
class EventTypeTest {

    @Test
    void mapsEveryDocumentedCodeToItsConstant() {
        assertThat(EventType.ofCode(1)).isEqualTo(EventType.NEW_LIMIT_ORDER);
        assertThat(EventType.ofCode(2)).isEqualTo(EventType.PARTIAL_CANCEL);
        assertThat(EventType.ofCode(3)).isEqualTo(EventType.DELETE);
        assertThat(EventType.ofCode(4)).isEqualTo(EventType.VISIBLE_EXECUTION);
        assertThat(EventType.ofCode(5)).isEqualTo(EventType.HIDDEN_EXECUTION);
        assertThat(EventType.ofCode(6)).isEqualTo(EventType.CROSS_TRADE);
        assertThat(EventType.ofCode(7)).isEqualTo(EventType.TRADING_HALT);
    }

    @Test
    void codeRoundTripsThroughOfCode() {
        for (EventType type : EventType.values()) {
            assertThat(EventType.ofCode(type.code())).isEqualTo(type);
        }
    }

    @Test
    void coversAllSevenLobsterTypesAndNoMore() {
        assertThat(EventType.values()).hasSize(7);
        assertThat(EventType.values()).extracting(EventType::code).containsExactly(1, 2, 3, 4, 5, 6, 7);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 8, -1, Integer.MAX_VALUE})
    void rejectsCodesLobsterDoesNotDefine(int code) {
        assertThatThrownBy(() -> EventType.ofCode(code))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown LOBSTER event type code: " + code);
    }
}
