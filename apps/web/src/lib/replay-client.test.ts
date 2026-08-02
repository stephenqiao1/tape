import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  backoffDelayMillis,
  ReplayClient,
  type ConnectionState,
  type ReplaySocket,
  type ReplaySocketListeners,
} from './replay-client';
import type { Frame } from './protocol';
import { SNAPSHOT_JSON, STATE_JSON } from './__fixtures__/protocol-frames';

/**
 * Reconnect, backoff and gap detection, driven by a fake socket and fake timers.
 *
 * Nothing here waits. The socket is behind a factory and the delays are behind vitest's timer
 * mocks, so a ten-second backoff is asserted exactly and costs nothing — the same reason the
 * engine's replay session takes its clock as a port.
 */

/** A socket the test opens, closes and feeds by hand. */
class FakeSocket implements ReplaySocket {
  closed = false;

  constructor(
    readonly url: string,
    readonly listeners: ReplaySocketListeners,
  ) {}

  close(): void {
    this.closed = true;
  }
}

function frameWithSeq(frameSeq: number): string {
  return JSON.stringify({
    type: 'DELTA',
    frameSeq,
    sessionTimestampNanos: 34_200_000_000_000 + frameSeq,
    seq: frameSeq,
    messages: 1,
    changes: [{ side: 'BUY', priceTicks: 100, shares: 5 }],
  });
}

describe('backoffDelayMillis', () => {
  it('doubles with each attempt up to the cap', () => {
    // Equal jitter: the delay is half the exponential plus up to half again. With random() at 1
    // the answer is the full exponential, which makes the doubling visible.
    const atMax = () => 1;
    expect(backoffDelayMillis(0, atMax, { baseMillis: 250, maxMillis: 10_000 })).toBe(250);
    expect(backoffDelayMillis(1, atMax, { baseMillis: 250, maxMillis: 10_000 })).toBe(500);
    expect(backoffDelayMillis(2, atMax, { baseMillis: 250, maxMillis: 10_000 })).toBe(1000);
    expect(backoffDelayMillis(10, atMax, { baseMillis: 250, maxMillis: 10_000 })).toBe(10_000);
  });

  it('keeps a floor of half the exponential', () => {
    // Full jitter can return nearly zero, which against a server that is refusing connections
    // is a retry storm. Equal jitter cannot.
    const atMin = () => 0;
    expect(backoffDelayMillis(0, atMin, { baseMillis: 250, maxMillis: 10_000 })).toBe(125);
    expect(backoffDelayMillis(3, atMin, { baseMillis: 250, maxMillis: 10_000 })).toBe(1000);
  });

  it('spreads clients that failed at the same instant', () => {
    const early = backoffDelayMillis(4, () => 0.1, { baseMillis: 250, maxMillis: 10_000 });
    const late = backoffDelayMillis(4, () => 0.9, { baseMillis: 250, maxMillis: 10_000 });

    expect(early).not.toBe(late);
    expect(early).toBeLessThan(late);
  });
});

describe('ReplayClient', () => {
  let sockets: FakeSocket[];
  let frames: Frame[];
  let states: ConnectionState[];
  let violations: string[];
  let client: ReplayClient;

  beforeEach(() => {
    vi.useFakeTimers();
    sockets = [];
    frames = [];
    states = [];
    violations = [];
    client = new ReplayClient({
      url: 'ws://test/ws/replay/AAPL/2012-06-21',
      // No jitter, so every asserted delay is the exact exponential.
      random: () => 1,
      backoff: { baseMillis: 100, maxMillis: 2000 },
      socketFactory: (url, listeners) => {
        const socket = new FakeSocket(url, listeners);
        sockets.push(socket);
        return socket;
      },
      handlers: {
        onFrame: (frame) => frames.push(frame),
        onConnectionState: (state) => states.push(state),
        onProtocolViolation: (reason) => violations.push(reason),
      },
    });
  });

  afterEach(() => {
    client.close();
    vi.useRealTimers();
  });

  function latest(): FakeSocket {
    const socket = sockets[sockets.length - 1];
    if (socket === undefined) {
      throw new Error('no socket was opened');
    }
    return socket;
  }

  it('reports connecting, then open', () => {
    client.connect();
    expect(client.connectionState.status).toBe('connecting');

    latest().listeners.onOpen();

    expect(client.connectionState.status).toBe('open');
    expect(states.map((state) => state.status)).toEqual(['connecting', 'open']);
  });

  it('delivers parsed frames', () => {
    client.connect();
    latest().listeners.onOpen();

    latest().listeners.onMessage(SNAPSHOT_JSON);
    latest().listeners.onMessage(STATE_JSON);

    expect(frames.map((frame) => frame.type)).toEqual(['SNAPSHOT', 'STATE']);
  });

  it('reports a malformed frame instead of delivering it', () => {
    client.connect();
    latest().listeners.onOpen();

    latest().listeners.onMessage('{"type":"SNAPSHOT","frameSeq":"one"}');

    expect(frames).toEqual([]);
    expect(violations).toHaveLength(1);
    expect(violations[0]).toContain('frameSeq');
  });

  it('reconnects with a doubling delay after each failure', () => {
    client.connect();
    latest().listeners.onOpen();

    latest().listeners.onClose(1006, 'gone');
    expect(client.connectionState.status).toBe('reconnecting');
    expect(client.connectionState.retryDelayMillis).toBe(100);
    expect(sockets).toHaveLength(1);

    vi.advanceTimersByTime(100);
    expect(sockets).toHaveLength(2);

    // Still failing: the next wait is twice as long.
    latest().listeners.onClose(1006, 'gone again');
    expect(client.connectionState.retryDelayMillis).toBe(200);
    vi.advanceTimersByTime(199);
    expect(sockets).toHaveLength(2);
    vi.advanceTimersByTime(1);
    expect(sockets).toHaveLength(3);
  });

  it('starts over from the base delay once a connection succeeds', () => {
    client.connect();
    latest().listeners.onClose(1006, 'gone');
    vi.advanceTimersByTime(100);
    latest().listeners.onClose(1006, 'gone');
    expect(client.connectionState.retryDelayMillis).toBe(200);

    vi.advanceTimersByTime(200);
    latest().listeners.onOpen();
    latest().listeners.onClose(1006, 'gone once more');

    // A connection that lived is not evidence the server is still overloaded.
    expect(client.connectionState.retryDelayMillis).toBe(100);
  });

  it('keeps the close code and reason the server sent', () => {
    client.connect();
    latest().listeners.onOpen();

    // 1003 NOT_ACCEPTABLE: the session was never ingested.
    latest().listeners.onClose(1003, 'no messages ingested for MSFT@2012-06-21');

    expect(client.connectionState.closeCode).toBe(1003);
    expect(client.connectionState.closeReason).toContain('MSFT');
  });

  it('stops reconnecting once closed by the caller', () => {
    client.connect();
    latest().listeners.onOpen();
    const opened = sockets.length;

    client.close();
    vi.advanceTimersByTime(60_000);

    expect(sockets).toHaveLength(opened);
    expect(client.connectionState.status).toBe('closed');
  });

  it('goes stale on a frame sequence gap and counts what it missed', () => {
    client.connect();
    latest().listeners.onOpen();
    latest().listeners.onMessage(frameWithSeq(1));
    latest().listeners.onMessage(frameWithSeq(2));

    expect(client.connectionState.stale).toBe(false);

    // Frames 3 and 4 were discarded by the server because this client was too slow: two of
    // them, which is the number a client should report rather than the size of the jump.
    latest().listeners.onMessage(frameWithSeq(5));

    expect(client.connectionState.stale).toBe(true);
    expect(client.connectionState.missedFrames).toBe(2);
  });

  it('clears stale when the resynchronising snapshot arrives', () => {
    client.connect();
    latest().listeners.onOpen();
    latest().listeners.onMessage(frameWithSeq(1));
    latest().listeners.onMessage(frameWithSeq(9));
    expect(client.connectionState.stale).toBe(true);

    // The protocol promises a SNAPSHOT after a drop. That is what repairs the book.
    latest().listeners.onMessage(JSON.stringify({ ...JSON.parse(SNAPSHOT_JSON), frameSeq: 10 }));

    expect(client.connectionState.stale).toBe(false);
    expect(frames.at(-1)?.type).toBe('SNAPSHOT');
  });

  it('treats a frame sequence that goes backwards as a violation, not a gap', () => {
    client.connect();
    latest().listeners.onOpen();
    latest().listeners.onMessage(frameWithSeq(5));

    latest().listeners.onMessage(frameWithSeq(3));

    expect(violations[0]).toContain('backwards');
    expect(client.connectionState.missedFrames).toBe(0);
  });

  it('does not report a gap on the first frame of a reconnected replay', () => {
    // One connection is one replay: a reconnect gets a new replay whose frames start at 1
    // again. Carrying the old expectation across would report a gap forever.
    client.connect();
    latest().listeners.onOpen();
    latest().listeners.onMessage(frameWithSeq(1));
    latest().listeners.onMessage(frameWithSeq(2));
    latest().listeners.onClose(1006, 'gone');

    vi.advanceTimersByTime(100);
    latest().listeners.onOpen();
    latest().listeners.onMessage(frameWithSeq(1));

    expect(client.connectionState.stale).toBe(false);
    expect(client.connectionState.missedFrames).toBe(0);
  });
});
