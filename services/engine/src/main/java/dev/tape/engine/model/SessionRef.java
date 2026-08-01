package dev.tape.engine.model;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Which symbol on which trading day. The natural key of everything stored.
 *
 * @param symbol venue ticker, e.g. {@code AAPL}.
 * @param sessionDate the trading date. A date, not an instant: LOBSTER timestamps are nanoseconds
 *     after midnight and the zone of that midnight is undocumented (docs/data-format.md §9), so
 *     pinning this to a zone would be inventing a fact.
 */
public record SessionRef(String symbol, LocalDate sessionDate) {

    public SessionRef {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(sessionDate, "sessionDate");
        if (symbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be blank");
        }
    }

    @Override
    public String toString() {
        return symbol + "@" + sessionDate;
    }
}
