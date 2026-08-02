import { describe, expect, it } from 'vitest';
import { ReplayResumer } from './replay-resume';
import type { StateFrame } from './protocol';

/**
 * Restoring a viewer's place across a reconnect.
 *
 * The ordering is the whole of it, so these tests walk the sequence a dropped socket actually
 * produces rather than poking methods in isolation.
 */

function stateFrame(sessionId: string, overrides: Partial<StateFrame> = {}): StateFrame {
  return {
    type: 'STATE',
    frameSeq: 1,
    sessionTimestampNanos: 34_200_000_000_000,
    sessionId,
    symbol: 'AAPL',
    sessionDate: '2012-06-21',
    state: 'PLAYING',
    speed: 1,
    positionNanos: 34_200_000_000_000,
    firstTimestampNanos: 34_200_000_000_000,
    lastTimestampNanos: 57_600_000_000_000,
    seq: 1,
    messagesReplayed: 0,
    messagesPerSecond: 0,
    droppedFrames: 0,
    lagging: false,
    tickIntervalNanos: 50_000_000,
    depth: 10,
    ...overrides,
  };
}

/** 15:30:00, well into the session and nowhere near where a fresh replay would open. */
const AFTERNOON = 55_800_000_000_000;

describe('ReplayResumer', () => {
  it('restores nothing on the first connect', () => {
    // There is nowhere to go back to, and seeking to a position nobody chose would be worse
    // than starting where the server put us.
    const resumer = new ReplayResumer();

    expect(resumer.onStateFrame(stateFrame('session-1'))).toEqual([]);
    expect(resumer.isResuming).toBe(false);
  });

  it('ignores the steady stream of state frames from the replay it is already watching', () => {
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));

    expect(resumer.onStateFrame(stateFrame('session-1', { positionNanos: AFTERNOON }))).toEqual([]);
    expect(resumer.onStateFrame(stateFrame('session-1', { speed: 500 }))).toEqual([]);
  });

  it('puts a reconnected replay back where it was, at the speed it was going', () => {
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));

    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 500, playing: true });
    const commands = resumer.onStateFrame(stateFrame('session-2'));

    // Speed before the seek: setting it afterwards would let a fast replay run past the target
    // in the gap between the two commands.
    expect(commands).toEqual([
      { command: 'setSpeed', speed: 500 },
      { command: 'seek', timestampNanos: AFTERNOON },
      { command: 'play' },
    ]);
    expect(resumer.isResuming).toBe(false);
  });

  it('actively pauses a replay that was paused, rather than leaving it', () => {
    // A reconnect whose URL carries autoplay=true opens *playing*. Omitting the pause would
    // silently resume a replay the user had deliberately stopped.
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));

    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 10, playing: false });

    expect(resumer.onStateFrame(stateFrame('session-2'))).toContainEqual({ command: 'pause' });
  });

  it('keeps the original target across a long run of failed attempts', () => {
    // Backoff means several retries before one succeeds, and each reports a disconnect. The
    // position from the *lost* connection is the one worth going back to.
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));

    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 500, playing: true });
    for (let attempt = 0; attempt < 5; attempt++) {
      // Later captures see a store that has not moved, or has been reset — either way they must
      // not overwrite what was remembered.
      resumer.captureOnDisconnect({ positionNanos: 0, speed: 1, playing: false });
    }

    expect(resumer.onStateFrame(stateFrame('session-2'))).toEqual([
      { command: 'setSpeed', speed: 500 },
      { command: 'seek', timestampNanos: AFTERNOON },
      { command: 'play' },
    ]);
  });

  it('holds the target until a replay actually opens', () => {
    // A reconnect that gets a socket but no replay — the server closes it again — must not lose
    // the place. The next successful connect is the one that restores it.
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));
    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 2, playing: true });

    expect(resumer.isResuming).toBe(true);
    resumer.captureOnDisconnect({ positionNanos: 1, speed: 1, playing: false });
    expect(resumer.isResuming).toBe(true);

    expect(resumer.onStateFrame(stateFrame('session-3'))).toContainEqual({
      command: 'seek',
      timestampNanos: AFTERNOON,
    });
  });

  it('restores again after a second disconnect', () => {
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));
    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 2, playing: true });
    resumer.onStateFrame(stateFrame('session-2'));

    resumer.captureOnDisconnect({ positionNanos: 40_000_000_000_000, speed: 25, playing: false });

    expect(resumer.onStateFrame(stateFrame('session-3'))).toEqual([
      { command: 'setSpeed', speed: 25 },
      { command: 'seek', timestampNanos: 40_000_000_000_000 },
      { command: 'pause' },
    ]);
  });

  it('does not try to resume a connection that never established one', () => {
    // The socket failed before any replay existed. There is no position to return to and the
    // first successful connect should be treated as a first connect.
    const resumer = new ReplayResumer();

    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 500, playing: true });

    expect(resumer.isResuming).toBe(false);
    expect(resumer.onStateFrame(stateFrame('session-1'))).toEqual([]);
  });

  it('treats the next connection as a first connect after a reset', () => {
    const resumer = new ReplayResumer();
    resumer.onStateFrame(stateFrame('session-1'));
    resumer.captureOnDisconnect({ positionNanos: AFTERNOON, speed: 2, playing: true });

    resumer.reset();

    expect(resumer.isResuming).toBe(false);
    expect(resumer.onStateFrame(stateFrame('session-2'))).toEqual([]);
  });
});
