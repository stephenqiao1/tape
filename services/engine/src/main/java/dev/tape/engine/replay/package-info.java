/**
 * The replay engine and the frames it produces.
 *
 * <p>This package sits <em>beside</em> {@code dev.tape.engine.service}, not below it: it is the
 * playback state machine, and like the book core it is deliberately free of the things that make
 * behaviour depend on the machine it runs on.
 *
 * <ul>
 *   <li>No Spring, no framework types in any signature.
 *   <li>No I/O and no sockets. It produces {@link dev.tape.engine.replay.Frame} values; something
 *       at the edge decides how they reach a client.
 *   <li>No logging. Dropped-frame counts and lag are <em>reported in the frames</em>; the
 *       transport is what writes them to a log.
 *   <li><b>No clock access.</b> Wall time arrives through {@link dev.tape.engine.port.Clock}, which
 *       is why {@code ReplaySessionTest} can assert an exact frame count for sixty seconds of
 *       session time without waiting six seconds for it. {@code System.nanoTime()} appears in
 *       exactly one production class, {@code dev.tape.engine.adapter.SystemClock}.
 *   <li>No randomness. Session ids are minted at the edge and passed in.
 * </ul>
 *
 * <p>The one thing it does not have that the core has is a ban on outward dependencies: it calls
 * {@code dev.tape.engine.service.SessionReplay} to apply a message, on purpose. That class is the
 * single definition of what applying a message means, shared with snapshot building and seeking. A
 * second loop here could be self-consistently wrong, and every test comparing a replay to a seek
 * would still pass.
 *
 * <h2>Threading</h2>
 *
 * <p>A {@link dev.tape.engine.replay.ReplaySession} is single-writer and holds no locks. Every
 * method must be called from one thread -- in production, the tick thread that
 * {@code dev.tape.engine.transport.ReplayRunner} confines it to. Commands arriving on HTTP threads
 * are queued and drained on that thread, never applied in place.
 */
package dev.tape.engine.replay;
