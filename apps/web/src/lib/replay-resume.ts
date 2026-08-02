import type { StateFrame } from './protocol';
import type { ReplayCommand } from './replay-commands';

/**
 * Puts a reconnected viewer back where it was.
 *
 * One connection is one replay: when a socket drops, the replay behind it is gone, and the
 * reconnect gets a *new* replay that opens at the session start with the speed from the URL.
 * Without this, a network blip at 15:30 drops the user back to 09:30 at 1x — the reconnect
 * technically succeeds and everything on screen is wrong.
 *
 * The state machine is small but the ordering is not obvious, so it lives here rather than
 * inline in a hook where it could only be tested through a socket and a fetch:
 *
 *  1. the socket drops — remember position, speed and whether it was playing;
 *  2. some number of failed attempts happen, which must not disturb what was remembered;
 *  3. a new replay opens and announces itself in a STATE frame with a *different* session id;
 *  4. that is the moment the restoring commands can be sent, because until then there is no id
 *     to address them to.
 *
 * The first connect of all is deliberately not a resume: there is nowhere to go back to, and
 * seeking to a position nobody chose would be worse than starting where the server put us.
 */

export interface ResumeTarget {
  readonly positionNanos: number;
  readonly speed: number;
  readonly playing: boolean;
}

export class ReplayResumer {
  private pending: ResumeTarget | null = null;
  private currentSessionId: string | null = null;

  /** True between losing a connection and restoring the position on a new one. */
  get isResuming(): boolean {
    return this.pending !== null;
  }

  /** The session id currently being watched, or null before the first STATE frame. */
  get sessionId(): string | null {
    return this.currentSessionId;
  }

  /**
   * Remembers where to come back to.
   *
   * Ignored when there is nothing to remember — no replay was ever established — and ignored on
   * every retry after the first, because by then the position in the store is whatever the *lost*
   * connection last reported and re-reading it would be a no-op at best.
   */
  captureOnDisconnect(target: ResumeTarget): void {
    if (this.currentSessionId === null || this.pending !== null) {
      return;
    }
    this.pending = target;
  }

  /**
   * The commands that restore a newly-opened replay, given the STATE frame that announced it.
   *
   * Returns nothing for a frame from the replay already being watched, which is almost all of
   * them: STATE arrives about once a second and only the first of a new session is interesting.
   *
   * The playback command is always sent, `play` or `pause`, rather than only when resuming a
   * playing replay. A reconnect whose URL carries `autoplay=true` opens *playing*, so restoring
   * a paused viewer means actively pausing it — leaving it out would silently resume a replay
   * the user had stopped.
   */
  onStateFrame(frame: StateFrame): ReplayCommand[] {
    if (frame.sessionId === this.currentSessionId) {
      return [];
    }
    this.currentSessionId = frame.sessionId;

    const target = this.pending;
    this.pending = null;
    if (target === null) {
      // The first connect. Nothing to restore.
      return [];
    }

    return [
      // Speed first: it does not move the position, and setting it after the seek would let a
      // fast replay run past the target between the two commands.
      { command: 'setSpeed', speed: target.speed },
      { command: 'seek', timestampNanos: target.positionNanos },
      target.playing ? { command: 'play' } : { command: 'pause' },
    ];
  }

  /** Forgets everything. For unmount, where the next connection is a fresh start by definition. */
  reset(): void {
    this.pending = null;
    this.currentSessionId = null;
  }
}
