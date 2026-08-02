/**
 * Reading market data off the wire, in the two formats this repository understands.
 *
 * <p>{@link dev.tape.engine.ingest.MessageSource} is the seam. Behind it sit a LOBSTER CSV reader
 * ({@code adapter.LobsterMessageSource}) and a binary NASDAQ TotalView-ITCH 5.0 decoder
 * ({@code ingest.itch}), and everything downstream -- the book, the detectors, the replay engine --
 * sees the same normalised events from either.
 *
 * <h2>Purity</h2>
 *
 * <p>This package and {@code ingest.itch} are pure on the terms {@code AGENTS.md} §1 sets: no
 * Spring, no I/O, no logging, no clock, no randomness, no environment. The ITCH decoder is
 * arithmetic over a {@link java.nio.ByteBuffer} somebody else opened, which is what lets it be
 * driven by bytes a test wrote by hand and benchmarked without a file system in the measurement.
 * Opening the file is {@code adapter.MappedItchFile}'s job, and it is four lines.
 *
 * <h2>Allocation</h2>
 *
 * <p>The ITCH path allocates <b>nothing</b> per message. That is not a nice-to-have here: a day of
 * ITCH is roughly 250 million messages, and a consumer following one symbol discards about 99.9% of
 * them. An object per discarded message would be a quarter of a billion objects to make and collect
 * in order to throw them all away.
 *
 * <p>Two decisions carry that:
 *
 * <ul>
 *   <li><b>A cursor, not an iterator.</b> {@code next()} advances and the accessors describe the
 *       current message. The value cannot be kept, which is the price;
 *       {@link dev.tape.engine.ingest.MessageSource#materialise()} exists for callers that need an
 *       object and can afford one.
 *   <li><b>The filter runs before the decode.</b> Two bytes are read -- the stock locate every ITCH
 *       message carries -- and an unwanted message is skipped by length with nothing else touched.
 * </ul>
 *
 * <h2>What the two formats do not share</h2>
 *
 * <p>LOBSTER carries price and side on every event, including cancels and executions. ITCH does
 * not: a cancel, execute, delete or replace names an order reference and nothing else, so a reader
 * has to remember what price and side each live order was added at. That is
 * {@code ingest.itch.ItchOrderIndex}, and it is the single largest difference in what the two
 * formats ask of their consumer.
 *
 * <h2>Package naming</h2>
 *
 * <p>The task named this package {@code com.tape.ingest.itch}. It is {@code dev.tape.engine.ingest}
 * here because {@code AGENTS.md} §4 fixes the base package at {@code dev.tape.engine} and the rest
 * of the repository follows it; two roots would be a split identity rather than a preference.
 */
package dev.tape.engine.ingest;
