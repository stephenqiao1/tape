package dev.tape.engine.transport;

/**
 * What a client asked for when it opened a replay.
 *
 * @param speed initial playback rate, session seconds per wall-clock second.
 * @param depth book levels per side.
 * @param autoplay whether to start playing without waiting for a command. Default true, so that
 *     pointing {@code websocat} at the endpoint shows a session running rather than one snapshot
 *     and silence. A UI that wants to open paused asks for it.
 */
public record ReplayOptions(double speed, int depth, boolean autoplay) {}
