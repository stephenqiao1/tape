/**
 * The order book core.
 *
 * <p>Everything in this package is <strong>pure</strong>. This is the load-bearing rule of the
 * repository and it is not negotiable. See {@code AGENTS.md} at the repository root for the full
 * contract; the short version is:
 *
 * <ul>
 *   <li>No Spring annotations, no dependency injection, no framework types.
 *   <li>No I/O: no files, no sockets, no database, no {@code System.out}.
 *   <li>No logging. Return facts; let a caller decide what is worth saying.
 *   <li>No clock access. Timestamps arrive as arguments.
 *   <li>No randomness. Same inputs produce the same outputs, forever.
 * </ul>
 *
 * <p>Everything this package needs is passed in. That is what makes book reconstruction replayable
 * against golden data, and it is why the core is never mocked in tests.
 */
package dev.tape.engine.book;
