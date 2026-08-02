import { describe, expect, it, vi } from 'vitest';
import { MarketFeed, type GridSink } from './market-feed';
import type { BookRow } from '../lib/book';
import type {
  DeltaFrame,
  SnapshotFrame,
  StateFrame,
  TradePrint,
  TradesFrame,
} from '../lib/protocol';
import type { TransportSink } from './replay-store';

/**
 * The feed: what reaches the grids, and what it costs to get there.
 *
 * Driven by an explicit `flush()` rather than an animation frame, so every assertion is about
 * what one paint would have produced. The grids are recording doubles — this file must stay
 * runnable in Node, and AG Grid's own behaviour is not what is under test.
 */

interface Recorded<TRow> {
  readonly transactions: { add?: TRow[]; addIndex?: number; update?: TRow[]; remove?: TRow[] }[];
  readonly resets: TRow[][];
}

function recordingSink<TRow>(): GridSink<TRow> & Recorded<TRow> {
  const transactions: Recorded<TRow>['transactions'] = [];
  const resets: TRow[][] = [];
  return {
    transactions,
    resets,
    applyTransaction: (transaction) => {
      transactions.push(transaction);
    },
    reset: (rows) => {
      resets.push(rows);
    },
  };
}

function recordingTransport(): TransportSink & { states: StateFrame[]; positions: number[] } {
  const states: StateFrame[] = [];
  const positions: number[] = [];
  return {
    states,
    positions,
    applyStateFrame: (frame) => {
      states.push(frame);
    },
    setPosition: (positionNanos) => {
      positions.push(positionNanos);
    },
  };
}

function snapshot(bids: [number, number][], asks: [number, number][], seq = 1): SnapshotFrame {
  return {
    type: 'SNAPSHOT',
    frameSeq: seq,
    sessionTimestampNanos: 34_200_000_000_000 + seq,
    seq,
    depth: 10,
    bids: bids.map(([priceTicks, shares]) => ({ priceTicks, shares })),
    asks: asks.map(([priceTicks, shares]) => ({ priceTicks, shares })),
  };
}

function delta(changes: DeltaFrame['changes'], seq: number): DeltaFrame {
  return {
    type: 'DELTA',
    frameSeq: seq,
    sessionTimestampNanos: 34_200_000_000_000 + seq,
    seq,
    messages: changes.length,
    changes,
  };
}

function trade(seq: number): TradePrint {
  return {
    seq,
    timestampNanos: 34_200_000_000_000 + seq,
    priceTicks: 5_853_300,
    shares: 100,
    aggressorSide: seq % 2 === 0 ? 'BUY' : 'SELL',
    hidden: false,
  };
}

function tradesFrame(seqs: number[], frameSeq = 1): TradesFrame {
  return {
    type: 'TRADES',
    frameSeq,
    sessionTimestampNanos: 34_200_000_000_000 + frameSeq,
    omitted: 0,
    trades: seqs.map(trade),
  };
}

function stateFrame(overrides: Partial<StateFrame> = {}): StateFrame {
  return {
    type: 'STATE',
    frameSeq: 1,
    sessionTimestampNanos: 34_200_000_000_000,
    sessionId: 'test-session',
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

function newFeed(tapeCapacity = 5000) {
  const transport = recordingTransport();
  const feed = new MarketFeed({ transport, tapeCapacity });
  const book = recordingSink<BookRow>();
  const tape = recordingSink<TradePrint>();
  feed.attachBookSink(book);
  feed.attachTapeSink(tape);
  return { feed, book, tape, transport };
}

describe('MarketFeed book updates', () => {
  it('sends one transaction per flush however many frames arrived', () => {
    // The load-bearing property at speed: twenty frames between two paints must cost one grid
    // update, not twenty. Coupling the grid to the network is what this whole file exists to
    // avoid.
    const { feed, book } = newFeed();
    feed.onFrame(snapshot([[100, 5]], [[110, 7]]));
    feed.flush();
    book.transactions.length = 0;

    for (let i = 0; i < 20; i++) {
      feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 5 + i }], 10 + i));
    }
    feed.flush();

    expect(book.transactions).toHaveLength(1);
    // Only the last value reaches the grid. The nineteen intermediate sizes were superseded
    // before anything could paint them, so drawing them would have been work for no one.
    expect(book.transactions[0]?.update?.map((row) => [row.priceTicks, row.shares])).toEqual([
      [100, 24],
    ]);
  });

  it('sends nothing when nothing changed', () => {
    const { feed, book } = newFeed();
    feed.onFrame(snapshot([[100, 5]], [[110, 7]]));
    feed.flush();
    book.transactions.length = 0;

    feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 5 }], 11));
    feed.flush();
    feed.flush();

    expect(book.transactions).toEqual([]);
  });

  it('marks the direction a level moved', () => {
    const { feed, book } = newFeed();
    feed.onFrame(snapshot([[100, 5]], [[110, 7]]));
    feed.flush();
    book.transactions.length = 0;

    feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 9 }], 11));
    feed.flush();
    feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 2 }], 12));
    feed.flush();

    expect(book.transactions[0]?.update?.[0]?.dir).toBe('up');
    expect(book.transactions[1]?.update?.[0]?.dir).toBe('down');
  });

  it('honours the depth the server reports', () => {
    const { feed, book } = newFeed();
    feed.onFrame(stateFrame({ depth: 1 }));
    feed.onFrame(
      snapshot(
        [
          [100, 5],
          [99, 6],
        ],
        [
          [110, 7],
          [111, 8],
        ],
      ),
    );

    feed.flush();

    expect(book.transactions[0]?.add?.map((row) => row.priceTicks)).toEqual([110, 100]);
  });
});

describe('MarketFeed tape updates', () => {
  it('adds prints newest first at the top of the grid', () => {
    const { feed, tape } = newFeed();

    feed.onFrame(tradesFrame([1, 2, 3]));
    feed.flush();

    const transaction = tape.transactions[0];
    expect(transaction?.addIndex).toBe(0);
    // Inserted at index 0 in this order, so seq 3 — the newest — ends up on the top row.
    expect(transaction?.add?.map((print) => print.seq)).toEqual([3, 2, 1]);
  });

  it('removes the prints the ring evicted so the grid matches the buffer', () => {
    const { feed, tape } = newFeed(4);
    feed.onFrame(tradesFrame([1, 2, 3, 4]));
    feed.flush();
    tape.transactions.length = 0;

    feed.onFrame(tradesFrame([5, 6], 2));
    feed.flush();

    expect(tape.transactions[0]?.add?.map((print) => print.seq)).toEqual([6, 5]);
    expect(tape.transactions[0]?.remove?.map((print) => print.seq)).toEqual([1, 2]);
  });

  it('resets rather than churning when the tape turns over completely in one flush', () => {
    // Five thousand adds plus five thousand removes to end up showing the last five thousand
    // prints is work for nothing; the reset is both cheaper and the reason `evicted` cannot grow.
    const { feed, tape } = newFeed(4);

    feed.onFrame(tradesFrame([1, 2, 3, 4, 5, 6, 7, 8, 9, 10]));
    feed.flush();

    expect(tape.transactions).toEqual([]);
    expect(tape.resets.at(-1)?.map((print) => print.seq)).toEqual([10, 9, 8, 7]);
  });

  it('never holds more prints than its capacity', () => {
    const { feed } = newFeed(100);

    for (let frame = 0; frame < 200; frame++) {
      feed.onFrame(
        tradesFrame(
          Array.from({ length: 500 }, (_, i) => frame * 500 + i + 1),
          frame + 1,
        ),
      );
      feed.flush();
    }

    // 100,000 prints pushed through a 100-deep buffer. A viewer that grew with the session
    // would be a memory leak with a five-minute fuse.
    expect(feed.tapeLength).toBe(100);
  });

  it('clears the tape when the replay rewinds past prints it still holds', () => {
    // A backward seek re-sends messages with seqs the tape already used, and seq is the row id.
    // Left alone AG Grid would be handed a duplicate.
    const { feed, tape } = newFeed();
    feed.onFrame(tradesFrame([100, 101, 102]));
    feed.flush();
    tape.resets.length = 0;

    feed.onFrame(snapshot([[100, 5]], [[110, 7]], 50));
    feed.flush();

    expect(feed.tapeLength).toBe(0);
    expect(tape.resets.at(-1)).toEqual([]);
  });

  it('keeps the tape across a resynchronising snapshot', () => {
    // A resync snapshot always arrives at or ahead of what the tape holds, so it cannot collide
    // — and throwing away a trader's tape because the network hiccuped would be its own bug.
    const { feed } = newFeed();
    feed.onFrame(tradesFrame([100, 101, 102]));
    feed.flush();

    feed.onFrame(snapshot([[100, 5]], [[110, 7]], 500));
    feed.flush();

    expect(feed.tapeLength).toBe(3);
  });
});

describe('MarketFeed transport updates', () => {
  it('publishes a state frame once per flush', () => {
    const { feed, transport } = newFeed();

    feed.onFrame(stateFrame({ messagesPerSecond: 1234 }));
    feed.onFrame(stateFrame({ messagesPerSecond: 5678 }));
    feed.flush();

    // The last one wins: an intermediate state that was superseded before a paint is not worth
    // a store write, let alone a React render.
    expect(transport.states).toHaveLength(1);
    expect(transport.states[0]?.messagesPerSecond).toBe(5678);
  });

  it('advances the clock from frames that are not state frames', () => {
    // STATE arrives about once a second; without this the session clock would tick once a
    // second instead of running.
    const { feed, transport } = newFeed();

    feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 5 }], 11));
    feed.flush();

    expect(transport.positions).toEqual([34_200_000_000_011]);
  });

  it('does not rewrite the position when it has not moved', () => {
    const { feed, transport } = newFeed();
    feed.onFrame(delta([{ side: 'BUY', priceTicks: 100, shares: 5 }], 11));
    feed.flush();
    transport.positions.length = 0;

    feed.flush();
    feed.flush();

    expect(transport.positions).toEqual([]);
  });
});

describe('MarketFeed lifecycle', () => {
  it('does not accumulate work while no grid is attached', () => {
    // A tab in the background gets no animation frames. Everything must still be bounded, and
    // nothing may be waiting to be replayed into a grid that mounts later.
    const transport = recordingTransport();
    const feed = new MarketFeed({ transport, tapeCapacity: 50 });

    for (let i = 0; i < 1000; i++) {
      feed.onFrame(tradesFrame([i + 1], i + 1));
      feed.flush();
    }

    expect(feed.tapeLength).toBe(50);
  });

  it('shows a late-mounting grid what the book already holds', () => {
    const transport = recordingTransport();
    const feed = new MarketFeed({ transport });
    feed.onFrame(snapshot([[100, 5]], [[110, 7]]));

    const book = recordingSink<BookRow>();
    feed.attachBookSink(book);

    expect(book.resets[0]?.map((row) => row.priceTicks)).toEqual([110, 100]);
  });

  it('pumps on the animation frame while running', () => {
    const transport = recordingTransport();
    // A queue rather than a single slot: the pump schedules the next callback from inside the
    // current one, so the test needs every paint it was asked for, not just the latest.
    const paints: (() => void)[] = [];
    const feed = new MarketFeed({
      transport,
      scheduleFrame: (callback) => paints.push(callback),
      cancelFrame: vi.fn(),
    });
    const book = recordingSink<BookRow>();
    feed.attachBookSink(book);

    feed.start();
    feed.onFrame(snapshot([[100, 5]], [[110, 7]]));
    expect(book.transactions).toEqual([]);

    // Nothing reaches the grid until a paint. That is the decoupling.
    paints[0]?.();

    expect(book.transactions).toHaveLength(1);
    // And the loop keeps itself going rather than stopping after one frame.
    expect(paints.length).toBeGreaterThan(1);
  });
});
