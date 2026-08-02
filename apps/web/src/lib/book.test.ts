import { describe, expect, it } from 'vitest';
import { BookModel, diffBookRows, indexRows, type BookRow } from './book';
import { parseFrame, type DeltaFrame, type SnapshotFrame } from './protocol';
import { DELTA_JSON, SNAPSHOT_JSON } from './__fixtures__/protocol-frames';

/**
 * The delta-application reducer.
 *
 * Everything the ladder shows comes through here, so these assertions are on real values — the
 * prices and sizes a trader would read off the screen — rather than on shapes.
 */

function snapshotFixture(): SnapshotFrame {
  const result = parseFrame(SNAPSHOT_JSON);
  if (result.kind !== 'frame' || result.frame.type !== 'SNAPSHOT') {
    throw new Error('fixture is not a SNAPSHOT frame');
  }
  return result.frame;
}

function deltaFixture(): DeltaFrame {
  const result = parseFrame(DELTA_JSON);
  if (result.kind !== 'frame' || result.frame.type !== 'DELTA') {
    throw new Error('fixture is not a DELTA frame');
  }
  return result.frame;
}

/** A delta carrying exactly these changes, with plausible envelope values. */
function delta(changes: DeltaFrame['changes'], seq = 100): DeltaFrame {
  return {
    type: 'DELTA',
    frameSeq: seq,
    sessionTimestampNanos: 34_200_000_000_000 + seq,
    seq,
    messages: changes.length,
    changes,
  };
}

function snapshot(bids: [number, number][], asks: [number, number][], seq = 1): SnapshotFrame {
  return {
    type: 'SNAPSHOT',
    frameSeq: seq,
    sessionTimestampNanos: 34_200_000_000_000,
    seq,
    depth: 10,
    bids: bids.map(([priceTicks, shares]) => ({ priceTicks, shares })),
    asks: asks.map(([priceTicks, shares]) => ({ priceTicks, shares })),
  };
}

function priced(rows: readonly BookRow[]): [number, number][] {
  return rows.map((row) => [row.priceTicks, row.shares]);
}

describe('BookModel', () => {
  it('takes its whole book from a snapshot', () => {
    const book = new BookModel();

    book.applySnapshot(snapshotFixture());

    expect(book.bidCount).toBe(2);
    expect(book.askCount).toBe(1);
    expect(book.seq).toBe(1);
    expect(priced(book.rows(10))).toEqual([
      [5_853_400, 200],
      [5_853_300, 100],
      [5_853_200, 300],
    ]);
  });

  it('applies a delta as an absolute size, not an increment', () => {
    const book = new BookModel();
    book.applySnapshot(snapshotFixture());

    book.applyDelta(deltaFixture());

    // The documented delta sets bid 585.33 to 500 — not 100 + 500 — and drops ask 585.34.
    expect(priced(book.rows(10))).toEqual([
      [5_853_300, 500],
      [5_853_200, 300],
    ]);
    expect(book.seq).toBe(4812);
  });

  it('leaves the same book when the same delta is applied twice', () => {
    // Absolute sizes make deltas idempotent, which is what lets a client that is unsure whether
    // it already applied one simply apply it again.
    const once = new BookModel();
    once.applySnapshot(snapshotFixture());
    once.applyDelta(deltaFixture());

    const twice = new BookModel();
    twice.applySnapshot(snapshotFixture());
    twice.applyDelta(deltaFixture());
    twice.applyDelta(deltaFixture());

    expect(priced(twice.rows(10))).toEqual(priced(once.rows(10)));
  });

  it('removes a level when a delta sets it to zero', () => {
    const book = new BookModel();
    book.applySnapshot(snapshot([[100, 5]], [[110, 7]]));

    book.applyDelta(delta([{ side: 'SELL', priceTicks: 110, shares: 0 }]));

    expect(book.askCount).toBe(0);
    expect(priced(book.rows(10))).toEqual([[100, 5]]);
  });

  it('adds a level a delta names for the first time', () => {
    const book = new BookModel();
    book.applySnapshot(snapshot([[100, 5]], [[110, 7]]));

    book.applyDelta(delta([{ side: 'BUY', priceTicks: 101, shares: 3 }]));

    expect(priced(book.rows(10))).toEqual([
      [110, 7],
      [101, 3],
      [100, 5],
    ]);
  });

  it('replaces the book wholesale on a resynchronising snapshot', () => {
    // The whole reason discarding deltas is safe: whatever state a client got into, a snapshot
    // puts it back on the rails without knowing what it missed.
    const book = new BookModel();
    book.applySnapshot(snapshot([[100, 5]], [[110, 7]]));
    book.applyDelta(delta([{ side: 'BUY', priceTicks: 99, shares: 11 }]));

    book.applySnapshot(snapshot([[200, 1]], [[210, 2]], 900));

    expect(priced(book.rows(10))).toEqual([
      [210, 2],
      [200, 1],
    ]);
    expect(book.seq).toBe(900);
  });

  it('orders the ladder as asks descending above bids descending', () => {
    const book = new BookModel();
    book.applySnapshot(
      snapshot(
        [
          [100, 1],
          [98, 2],
          [99, 3],
        ],
        [
          [110, 4],
          [112, 5],
          [111, 6],
        ],
      ),
    );

    // A single price-descending sequence, which only holds because the book is never crossed.
    expect(priced(book.rows(10))).toEqual([
      [112, 5],
      [111, 6],
      [110, 4],
      [100, 1],
      [99, 3],
      [98, 2],
    ]);
  });

  it('caps the ladder at the requested depth', () => {
    const book = new BookModel();
    book.applySnapshot(
      snapshot(
        [
          [100, 1],
          [99, 1],
          [98, 1],
        ],
        [
          [110, 1],
          [111, 1],
          [112, 1],
        ],
      ),
    );

    // Two a side, so the two best of each — the deepest levels are the ones dropped.
    expect(priced(book.rows(2))).toEqual([
      [111, 1],
      [110, 1],
      [100, 1],
      [99, 1],
    ]);
  });

  it('forgets everything when cleared', () => {
    const book = new BookModel();
    book.applySnapshot(snapshot([[100, 5]], [[110, 7]]));

    book.clear();

    expect(book.rows(10)).toEqual([]);
    expect(book.seq).toBe(0);
  });
});

describe('cumulative depth', () => {
  it('accumulates outward from the touch on each side', () => {
    const book = new BookModel();
    book.applySnapshot(
      snapshot(
        [
          [100, 10],
          [99, 20],
          [98, 30],
        ],
        [
          [110, 5],
          [111, 15],
          [112, 25],
        ],
      ),
    );

    const rows = book.rows(10);

    // Asks run 112, 111, 110 down the screen; cumulative counts up from the best ask (110),
    // so the deepest row carries the total and the touch carries its own size alone.
    expect(rows.map((row) => [row.priceTicks, row.cumulative])).toEqual([
      [112, 45],
      [111, 20],
      [110, 5],
      [100, 10],
      [99, 30],
      [98, 60],
    ]);
  });
});

describe('diffBookRows', () => {
  const book = new BookModel();

  function rowsFor(bids: [number, number][], asks: [number, number][]): BookRow[] {
    book.clear();
    book.applySnapshot(snapshot(bids, asks));
    return book.rows(10);
  }

  it('adds every row when the grid is empty', () => {
    const next = rowsFor([[100, 5]], [[110, 7]]);

    const transaction = diffBookRows(new Map(), next);

    expect(priced(transaction.add)).toEqual([
      [110, 7],
      [100, 5],
    ]);
    expect(transaction.update).toEqual([]);
    expect(transaction.remove).toEqual([]);
  });

  it('emits nothing when nothing moved', () => {
    // The common case between ticks. A ladder that re-sent twenty unchanged rows twenty times a
    // second would defeat both AG Grid's diffing and the flash.
    const previous = indexRows(rowsFor([[100, 5]], [[110, 7]]));
    const next = rowsFor([[100, 5]], [[110, 7]]);

    const transaction = diffBookRows(previous, next);

    expect(transaction).toEqual({ add: [], update: [], remove: [] });
  });

  it('marks a level whose size grew as up, and one that shrank as down', () => {
    const previous = indexRows(
      rowsFor(
        [
          [100, 5],
          [99, 8],
        ],
        [[110, 7]],
      ),
    );
    const next = rowsFor(
      [
        [100, 9],
        [99, 3],
      ],
      [[110, 7]],
    );

    const transaction = diffBookRows(previous, next);

    expect(transaction.update.map((row) => [row.priceTicks, row.shares, row.dir])).toEqual([
      [100, 9, 'up'],
      [99, 3, 'down'],
    ]);
    expect(transaction.add).toEqual([]);
    expect(transaction.remove).toEqual([]);
  });

  it('updates a level whose cumulative shifted without flashing it', () => {
    // 99's own size did not change — something above it did. It needs a redraw so the
    // cumulative column is right, but flashing it would claim a trade that never happened.
    const previous = indexRows(
      rowsFor(
        [
          [100, 5],
          [99, 8],
        ],
        [],
      ),
    );
    const next = rowsFor(
      [
        [100, 50],
        [99, 8],
      ],
      [],
    );

    const transaction = diffBookRows(previous, next);

    expect(transaction.update.map((row) => [row.priceTicks, row.cumulative, row.dir])).toEqual([
      [100, 50, 'up'],
      [99, 58, null],
    ]);
  });

  it('removes a row whose price left the view', () => {
    const previous = indexRows(rowsFor([[100, 5]], [[110, 7]]));
    const next = rowsFor([[100, 5]], []);

    const transaction = diffBookRows(previous, next);

    expect(priced(transaction.remove)).toEqual([[110, 7]]);
    expect(transaction.add).toEqual([]);
  });

  it('keys rows by price so a moving ladder updates rather than churns', () => {
    // Row identity is the price, which is what makes "the size at 585.33 changed" expressible
    // at all. Keyed by ladder position, this would be an update of every row instead.
    const previous = indexRows(rowsFor([[100, 5]], [[110, 7]]));
    const next = rowsFor(
      [
        [100, 5],
        [99, 1],
      ],
      [[110, 7]],
    );

    const transaction = diffBookRows(previous, next);

    expect(priced(transaction.add)).toEqual([[99, 1]]);
    expect(transaction.update).toEqual([]);
    expect(transaction.remove).toEqual([]);
    expect(transaction.add[0]?.id).toBe('99');
  });
});
