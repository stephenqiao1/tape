package dev.tape.engine.replay;

/** Where a replay is in its lifecycle. */
public enum PlaybackState {

    /**
     * Positioned but not advancing, and not yet started. A replay opens here and returns here when
     * it reaches the end of the session.
     */
    STOPPED,

    /** Advancing: each tick moves the position by the elapsed wall time times the speed. */
    PLAYING,

    /**
     * Deliberately held. Distinct from {@link #STOPPED} because a pause is a user's decision and
     * the end of a session is not, and a client draws them differently.
     */
    PAUSED
}
