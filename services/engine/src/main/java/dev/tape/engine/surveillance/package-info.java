/**
 * Rule-based manipulation detectors.
 *
 * <p><strong>No model is involved anywhere in this package.</strong> Detection is arithmetic over
 * the message stream and the reconstructed book, so the same input bytes produce the same alerts on
 * any machine, forever -- the property the whole repository exists to protect. A detector that
 * asked a model would be a detector whose output nobody could reproduce, and an alert nobody can
 * reproduce is an allegation rather than a finding.
 *
 * <p>Pure, on the same terms as {@code dev.tape.engine.book} and for the same reason:
 *
 * <ul>
 *   <li>No Spring, no framework types in any signature.
 *   <li>No I/O. Detectors return {@link dev.tape.engine.surveillance.Alert} values; something at
 *       the edge decides whether they go to a socket, a table, or nowhere.
 *   <li>No logging.
 *   <li>No clock. Every time a detector reasons about is a session timestamp that arrived in a
 *       message. Wall-clock time would make an alert depend on when the scan ran.
 *   <li>No randomness and no iteration over unordered collections. Alerts come out in message
 *       order, always the same ones.
 *   <li>No thresholds inline. Every number a detector compares against lives in
 *       {@link dev.tape.engine.surveillance.SurveillanceConfig} and is documented in
 *       {@code docs/detectors/}.
 * </ul>
 *
 * <h2>What these detect</h2>
 *
 * <p>Shapes, not crimes. Every rule here has legitimate market behaviour that produces the same
 * shape -- a market maker repricing a ladder looks like layering, an iceberg replenishing looks
 * like spoofing. Each detector's doc has a false-positive section, and those sections are the most
 * important part of the documentation. Output is a review queue for a human, and the viewer's
 * click-to-seek exists so that reviewing means watching the book rather than reading a score.
 *
 * <p><b>There is no participant identity in this data.</b> LOBSTER carries none, and
 * {@code docs/data-format.md} §9.4 records that even the uniqueness scope of an order id is
 * unstated. Where a rule needs to group activity it groups by an explicitly named proxy, and no
 * alert claims to have identified an actor, because none of them can.
 *
 * <h2>Threading</h2>
 *
 * <p>Detectors are stateful and single-writer. One pipeline belongs to one replay or one batch
 * scan; sharing one across threads is a design error rather than something to guard.
 */
package dev.tape.engine.surveillance;
