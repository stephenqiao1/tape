import type { BookLevel, DeltaFrame, Side, SnapshotFrame } from './protocol';

/**
 * The client's copy of the top-N book, and the diff that turns it into grid rows.
 *
 * Deliberately mutable and deliberately outside React. At 1000x the server emits twenty frames a
 * second, each of which can move every level; rebuilding an immutable book and re-rendering a
 * component tree per frame would spend the entire frame budget on reconciliation for a picture
 * that changes twenty times a second regardless. So this is a plain object graph that the feed
 * mutates, and the grid is updated through a transaction.
 *
 * Everything here is pure in the sense that matters for testing: no clock, no I/O, no globals.
 * Feed it frames, ask it for rows.
 */

/** Which way a level's size moved, for the flash. `null` when the size did not change. */
export type SizeDirection = 'up' | 'down' | null;

/** One rendered ladder row. The object handed to AG Grid, so it is flat and cheap to read. */
export interface BookRow {
  /**
   * The AG Grid row id: the price, as a string.
   *
   * Price is a safe identity because the engine refuses to produce a crossed book, so no price
   * is on both sides at once. Keying by price rather than by ladder position is what makes the
   * flash mean "the size at this price changed" instead of "row 7 now shows a different price".
   */
  readonly id: string;
  readonly side: Side;
  readonly priceTicks: number;
  readonly shares: number;
  /** Depth from the touch outward, inclusive of this level. */
  readonly cumulative: number;
  /**
   * Orders resting at this level, or `null` — which is what it always is today.
   *
   * The protocol does not carry it: `BookLevel` is `{ priceTicks, shares }` because the engine's
   * `BookSnapshot` aggregates each level to a single size. The field exists so the column has
   * somewhere to read from the day the wire format carries it, and is `null` rather than `0`
   * because "no orders" and "we were not told" are different facts.
   */
  readonly orderCount: number | null;
  readonly dir: SizeDirection;
}

export interface BookRowTransaction {
  readonly add: BookRow[];
  readonly update: BookRow[];
  readonly remove: BookRow[];
}

const EMPTY_TRANSACTION: BookRowTransaction = { add: [], update: [], remove: [] };

/**
 * The top-N book as the client understands it.
 *
 * Bounded by construction: the server sends at most `depth` levels a side and says so when one
 * leaves the window, so each map holds at most `depth` entries. {@link rows} caps at `depth`
 * anyway — a dropped removal would otherwise leave a stale level visible until the next
 * resynchronising snapshot, and showing a level that is no longer in the book is worse than
 * showing one fewer.
 */
export class BookModel {
  private readonly bids = new Map<number, number>();
  private readonly asks = new Map<number, number>();

  /** Seq of the last message the server had applied when it sent what we last consumed. */
  private lastSeq = 0;

  private lastFrameSeq = 0;

  get seq(): number {
    return this.lastSeq;
  }

  get frameSeq(): number {
    return this.lastFrameSeq;
  }

  get bidCount(): number {
    return this.bids.size;
  }

  get askCount(): number {
    return this.asks.size;
  }

  /** Replaces the book wholesale. The only operation that can repair a book after dropped frames. */
  applySnapshot(frame: SnapshotFrame): void {
    this.bids.clear();
    this.asks.clear();
    for (const level of frame.bids) {
      this.setLevel(this.bids, level);
    }
    for (const level of frame.asks) {
      this.setLevel(this.asks, level);
    }
    this.lastSeq = frame.seq;
    this.lastFrameSeq = frame.frameSeq;
  }

  private setLevel(side: Map<number, number>, level: BookLevel): void {
    // A snapshot should never carry an empty level, but honouring the delta rule here costs
    // nothing and keeps "zero means absent" true everywhere in this class.
    if (level.shares > 0) {
      side.set(level.priceTicks, level.shares);
    }
  }

  /**
   * Applies coalesced level changes.
   *
   * `shares` is absolute, so this is idempotent: applying the same delta twice leaves the same
   * book. `shares === 0` removes the level, which the protocol defines as "no longer in your
   * view" — either emptied or pushed out of the top N, and a client holding N levels treats
   * those identically.
   */
  applyDelta(frame: DeltaFrame): void {
    for (const change of frame.changes) {
      const side = change.side === 'BUY' ? this.bids : this.asks;
      if (change.shares === 0) {
        side.delete(change.priceTicks);
      } else {
        side.set(change.priceTicks, change.shares);
      }
    }
    this.lastSeq = frame.seq;
    this.lastFrameSeq = frame.frameSeq;
  }

  /** Empties the book. For a disconnect, where the next thing shown must not be stale. */
  clear(): void {
    this.bids.clear();
    this.asks.clear();
    this.lastSeq = 0;
    this.lastFrameSeq = 0;
  }

  /**
   * The ladder, in display order: asks descending, then bids descending.
   *
   * That concatenation is a single price-descending sequence, which is only true because the
   * book is never crossed — every ask is above every bid. The grid leans on it: one
   * price-descending sort keeps rows in ladder order through arbitrary transactions, with no
   * per-row index juggling.
   */
  rows(depth: number): BookRow[] {
    const asks = takeSorted(this.asks, depth, (a, b) => a - b);
    const bids = takeSorted(this.bids, depth, (a, b) => b - a);

    const rows: BookRow[] = new Array<BookRow>(asks.length + bids.length);
    let index = 0;

    // Asks accumulate from the best (lowest) ask outward, then reverse for display so the
    // deepest ask sits at the top of the ladder and the touch is in the middle.
    const askRows: BookRow[] = new Array<BookRow>(asks.length);
    let cumulative = 0;
    for (let i = 0; i < asks.length; i++) {
      const level = asks[i];
      if (level === undefined) {
        continue;
      }
      cumulative += level.shares;
      askRows[i] = toRow('SELL', level, cumulative);
    }
    for (let i = askRows.length - 1; i >= 0; i--) {
      const row = askRows[i];
      if (row !== undefined) {
        rows[index++] = row;
      }
    }

    cumulative = 0;
    for (let i = 0; i < bids.length; i++) {
      const level = bids[i];
      if (level === undefined) {
        continue;
      }
      cumulative += level.shares;
      rows[index++] = toRow('BUY', level, cumulative);
    }

    rows.length = index;
    return rows;
  }
}

function toRow(side: Side, level: BookLevel, cumulative: number): BookRow {
  return {
    id: level.priceTicks.toString(),
    side,
    priceTicks: level.priceTicks,
    shares: level.shares,
    cumulative,
    orderCount: null,
    dir: null,
  };
}

function takeSorted(
  side: ReadonlyMap<number, number>,
  depth: number,
  compare: (a: number, b: number) => number,
): BookLevel[] {
  const prices: number[] = new Array<number>(side.size);
  let i = 0;
  for (const price of side.keys()) {
    prices[i++] = price;
  }
  prices.sort(compare);

  const wanted = Math.min(depth, prices.length);
  const levels: BookLevel[] = new Array<BookLevel>(wanted);
  for (let j = 0; j < wanted; j++) {
    const price = prices[j];
    if (price === undefined) {
      continue;
    }
    levels[j] = { priceTicks: price, shares: side.get(price) ?? 0 };
  }
  return levels;
}

/**
 * The minimum set of row operations that turns `previous` into `next`.
 *
 * A ladder redraw is 20 rows, so a full replace would also be correct — but it would make every
 * cell in the grid change identity twenty times a second, which defeats both AG Grid's row
 * diffing and the flash. Emitting only what moved means a quiet book costs nothing and a busy
 * one costs what it actually changed.
 *
 * `dir` is derived here rather than in the model because it is a property of the *transition*
 * between two rendered states, not of the book. A level whose cumulative shifted because
 * something above it moved is an update with no direction: its own size did not change, so it
 * must not flash.
 */
export function diffBookRows(
  previous: ReadonlyMap<string, BookRow>,
  next: readonly BookRow[],
): BookRowTransaction {
  if (previous.size === 0 && next.length === 0) {
    return EMPTY_TRANSACTION;
  }

  const add: BookRow[] = [];
  const update: BookRow[] = [];
  const remove: BookRow[] = [];
  const seen = new Set<string>();

  for (const row of next) {
    seen.add(row.id);
    const before = previous.get(row.id);
    if (before === undefined) {
      add.push(row);
      continue;
    }
    if (before.shares === row.shares) {
      // Same size. Only worth an update if something else on the row is now wrong.
      if (before.cumulative !== row.cumulative || before.side !== row.side) {
        update.push(row);
      }
      continue;
    }
    update.push({ ...row, dir: row.shares > before.shares ? 'up' : 'down' });
  }

  for (const [id, row] of previous) {
    if (!seen.has(id)) {
      remove.push(row);
    }
  }

  return { add, update, remove };
}

/** Indexes rows by id, for the next diff to compare against. */
export function indexRows(rows: readonly BookRow[]): Map<string, BookRow> {
  const index = new Map<string, BookRow>();
  for (const row of rows) {
    index.set(row.id, row);
  }
  return index;
}
