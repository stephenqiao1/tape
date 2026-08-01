package dev.tape.engine.adapter;

import java.nio.file.Path;

/**
 * Thrown when a row of a LOBSTER message file cannot be decoded.
 *
 * <p>Unchecked because it travels out of a {@link java.util.stream.Stream} pipeline, which cannot
 * declare checked exceptions. It is never caught and turned into a skipped row: a message that
 * cannot be read is data corruption, and the caller has to know.
 *
 * <p>The offending line is carried verbatim so a failure can be reproduced from the message alone.
 */
public final class MalformedMessageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient Path source;
    private final long row;
    private final String line;

    MalformedMessageException(Path source, long row, String line, String why) {
        super(source + ":" + row + ": " + why + " -- in: " + line);
        this.source = source;
        this.row = row;
        this.line = line;
    }

    /** The file the bad row came from. */
    public Path source() {
        return source;
    }

    /** 1-based row number within {@link #source()}. */
    public long row() {
        return row;
    }

    /** The raw line, exactly as read. */
    public String line() {
        return line;
    }
}
