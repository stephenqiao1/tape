package dev.tape.engine.adapter;

import dev.tape.engine.ingest.MessageSource;
import dev.tape.engine.model.EventType;
import dev.tape.engine.model.MarketMessage;
import dev.tape.engine.model.Side;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.stream.Stream;

/**
 * The existing LOBSTER CSV reader, behind {@link MessageSource}.
 *
 * <p>An adapter, not a rewrite. {@link LobsterMessageReader} already parses the format correctly
 * and is covered by golden tests over all 400,391 rows of the sample; wrapping it is what makes the
 * two formats comparable without putting the CSV path's correctness back in play.
 *
 * <h2>This one allocates, and that is the point of the comparison</h2>
 *
 * <p>The reader produces a {@link MarketMessage} per row, so this source allocates one object per
 * event where {@code Itch50MessageSource} allocates none. That is not a defect being papered over
 * -- it is the honest baseline the ITCH path is measured against, and hiding it behind a flyweight
 * facade would make the benchmark compare two things that were never different.
 *
 * <p>There is a floor underneath it too: a CSV row is text. Every field costs a decimal parse and
 * the line itself is a {@code String}, so a text format has a cost a binary one simply does not
 * have, whatever either reader does about objects.
 */
public final class LobsterMessageSource implements MessageSource {

    private final Stream<MarketMessage> stream;
    private final Iterator<MarketMessage> rows;

    private MarketMessage current;

    public LobsterMessageSource(Path csv) {
        try {
            this.stream = LobsterMessageReader.stream(csv);
        } catch (IOException e) {
            throw new UncheckedIOException("could not open " + csv, e);
        }
        this.rows = stream.iterator();
    }

    @Override
    public boolean next() {
        if (!rows.hasNext()) {
            return false;
        }
        current = rows.next();
        return true;
    }

    @Override
    public long seq() {
        return current.seq();
    }

    @Override
    public long timestampNanos() {
        return current.timestampNanos();
    }

    @Override
    public EventType type() {
        return current.type();
    }

    @Override
    public long orderId() {
        return current.orderId();
    }

    @Override
    public int shares() {
        return current.shares();
    }

    @Override
    public long priceTicks() {
        return current.priceTicks();
    }

    @Override
    public Side side() {
        return current.side();
    }

    /**
     * The object the reader already built.
     *
     * <p>Overridden to hand back what exists rather than copying its seven fields into a second
     * identical record -- the default would allocate twice per row for no gain.
     */
    @Override
    public MarketMessage materialise() {
        return current;
    }

    @Override
    public void close() {
        stream.close();
    }
}
