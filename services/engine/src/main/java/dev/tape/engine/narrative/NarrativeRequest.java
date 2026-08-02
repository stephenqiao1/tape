package dev.tape.engine.narrative;

import dev.tape.engine.book.BookSnapshot;
import dev.tape.engine.surveillance.Alert;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Everything the narrative layer is allowed to see about one alert.
 *
 * <p>This record is the boundary. The service cannot fetch anything, so whatever is not in here
 * does not exist as far as a narrative is concerned -- there is no message stream behind it, no
 * order book to query, no other alerts to compare against beyond the complexity already measured.
 * Widening what a narrative can reason about means widening this record, in a diff a reviewer can
 * see, which is the point.
 *
 * @param symbol which instrument, for the prose to name.
 * @param sessionDate which trading day.
 * @param alert the finding, exactly as the detector produced it. Immutable, and nothing downstream
 *     of here can hand back a changed one.
 * @param book the top of the book at the moment the pattern ended, already rendered by the caller
 *     to the configured depth. A compact rendering, not a handle: the narrative layer is shown a
 *     photograph of the book, never given the book.
 * @param complexity the measurement {@link ModelRouter} decides on, computed by the caller from
 *     the alert and its neighbours.
 */
public record NarrativeRequest(
        String symbol, LocalDate sessionDate, Alert alert, BookSnapshot book, AlertComplexity complexity) {

    public NarrativeRequest {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(sessionDate, "sessionDate");
        Objects.requireNonNull(alert, "alert");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(complexity, "complexity");
        if (symbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be blank");
        }
    }
}
