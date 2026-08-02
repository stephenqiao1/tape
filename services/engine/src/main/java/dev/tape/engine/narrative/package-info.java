/**
 * Plain-English explanations of alerts that deterministic detectors already produced.
 *
 * <h2>The constraint</h2>
 *
 * <p><strong>Nothing in this package detects anything.</strong> Detection happens in
 * {@code dev.tape.engine.surveillance}, is rule-based, and is reproducible byte for byte. This
 * package takes a finished {@link dev.tape.engine.surveillance.Alert} and returns
 * {@link dev.tape.engine.narrative.Narrative} -- text and the telemetry of producing it. That is
 * the entire contract.
 *
 * <p>The constraint is not a convention anybody has to remember. It is enforced three ways, and
 * {@code NarrativeIsolationTest} fails the build if any of them erodes:
 *
 * <ol>
 *   <li><b>By type.</b> {@link dev.tape.engine.narrative.NarrativeService#describe} returns
 *       {@code Narrative}. There is no method in this package that returns an {@code Alert}, a
 *       collection of alerts, or a boolean a caller could read as "suppress this". The type system
 *       has no way to express creating, deleting or editing a finding, so no amount of prompt
 *       drift can produce one.
 *   <li><b>By dependency.</b> This package may not reference the message stream or the pipeline
 *       that produced the alert -- not {@code MessageStore}, {@code ReplaySource},
 *       {@code SessionMessage}, {@code MarketMessage}, {@code SessionReplay},
 *       {@code Detector}, {@code DetectorPipeline}, {@code AlertSink} or {@code AlertStore}. It
 *       cannot go and look at the data, so it cannot form an opinion the detector did not.
 *       Everything it is allowed to see arrives as an argument, exactly as in
 *       {@code dev.tape.engine.book}.
 *   <li><b>By the prompt.</b> {@link dev.tape.engine.narrative.PromptBuilder} tells the model to
 *       state only what is in the evidence and refuses it the question of intent. Manipulation
 *       intent is a legal determination, not a model output, and the system prompt says so in
 *       those words.
 * </ol>
 *
 * <p>The first two are structural and the third is not. That ordering is deliberate: a prompt is a
 * request, and a request is the weakest guarantee available. The prompt exists to improve the text,
 * not to hold the boundary.
 *
 * <h2>Purity</h2>
 *
 * <p>Pure, on the same terms as {@code surveillance}: no Spring, no I/O, no logging, no clock, no
 * randomness, no environment. {@link dev.tape.engine.narrative.LanguageModel} is declared here as
 * an interface -- the way {@code surveillance.AlertSink} is -- and implemented in
 * {@code dev.tape.engine.adapter}, which is where HTTP, API keys and wall-clock timing belong. The
 * latency of a call is measured by the adapter making it, because that is the only place that can
 * measure it honestly.
 *
 * <p>Determinism is weaker here than anywhere else in the repository, and the split exists so it
 * can be. A model asked the same question twice may answer differently; a detector may not. Which
 * side of the line a thing is on is the first question to ask about any change here.
 *
 * <h2>Cost</h2>
 *
 * <p>Every call records input tokens, output tokens, model, provider and latency, and computes its
 * own cost from prices that live in {@link dev.tape.engine.narrative.ModelSpec}. Cost is integer
 * micros throughout, per {@code AGENTS.md} §4 -- floating-point money is not money.
 *
 * <p>See {@code docs/ai-architecture.md}.
 */
package dev.tape.engine.narrative;
