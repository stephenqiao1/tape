import {
  BookModel,
  diffBookRows,
  indexRows,
  type BookRow,
  type BookRowTransaction,
} from '../lib/book';
import { RingBuffer } from '../lib/ring-buffer';
import type { Frame, TradePrint } from '../lib/protocol';
import type { TransportSink } from './replay-store';

/**
 * The hot path: frames in, grid transactions out, no React in between.
 *
 * Two rates are at work and they must not be coupled. The server emits frames on its own tick —
 * twenty a second, each of which can carry five hundred prints — while the browser paints sixty
 * times a second and only when it can. Applying a frame straight to a grid would tie rendering
 * to the network, and applying it to React state would tie it to reconciliation.
 *
 * So `onFrame` does the cheapest possible thing: mutate a book, push into a ring, set a flag.
 * A `requestAnimationFrame` loop then drains whatever accumulated into one transaction per
 * grid per paint. Ten frames arriving inside one animation frame produce one grid update, and a
 * tab in the background produces none at all — which is exactly why every buffer here is
 * bounded rather than merely capped in the common case.
 */

/** What a grid must offer the feed. Deliberately not AG Grid's API: this file stays testable in Node. */
export interface GridSink<TRow> {
  applyTransaction(transaction: {
    add?: TRow[];
    addIndex?: number;
    update?: TRow[];
    remove?: TRow[];
  }): void;
  /** Replaces every row. For when computing a diff would cost more than starting over. */
  reset(rows: TRow[]): void;
}

/** Prints held for the tape. The cap the task specifies, and the bound on this file's memory. */
export const TAPE_CAPACITY = 5000;

export interface MarketFeedOptions {
  readonly transport: TransportSink;
  readonly tapeCapacity?: number;
  /** Injected so tests can pump deterministically instead of waiting for a paint. */
  readonly scheduleFrame?: (callback: () => void) => number;
  readonly cancelFrame?: (handle: number) => void;
}

export class MarketFeed {
  private readonly book = new BookModel();
  private readonly trades: RingBuffer<TradePrint>;
  private readonly transport: TransportSink;
  private readonly scheduleFrame: (callback: () => void) => number;
  private readonly cancelFrame: (handle: number) => void;

  private bookSink: GridSink<BookRow> | null = null;
  private tapeSink: GridSink<TradePrint> | null = null;

  /** The rows the grid is currently showing, for the next diff to compare against. */
  private publishedRows: Map<string, BookRow> = new Map();

  private bookDirty = false;
  private depth = 10;

  /** Prints pushed since the last flush. Never exceeds the capacity; see {@link noteTrade}. */
  private tradesAdded = 0;

  /** Rows the ring evicted since the last flush, so the grid can drop them. Bounded by capacity. */
  private evicted: TradePrint[] = [];

  /** Set when the tape turned over completely, where a reset beats thousands of row operations. */
  private tapeResetNeeded = false;

  private pendingState: Frame | null = null;
  private pendingPositionNanos: number | null = null;
  private lastPublishedPositionNanos = -1;

  private animationHandle: number | null = null;
  private running = false;

  constructor(options: MarketFeedOptions) {
    this.transport = options.transport;
    this.trades = new RingBuffer<TradePrint>(options.tapeCapacity ?? TAPE_CAPACITY);
    this.scheduleFrame = options.scheduleFrame ?? ((callback) => requestAnimationFrame(callback));
    this.cancelFrame =
      options.cancelFrame ??
      ((handle) => {
        cancelAnimationFrame(handle);
      });
  }

  /** The book, for assertions. Not for rendering — the grid is fed by transaction. */
  get bookModel(): BookModel {
    return this.book;
  }

  get tapeLength(): number {
    return this.trades.length;
  }

  attachBookSink(sink: GridSink<BookRow> | null): void {
    this.bookSink = sink;
    if (sink !== null) {
      // A grid that mounts after frames have arrived starts from whatever the book already
      // holds, rather than staying blank until the next level happens to move.
      this.publishedRows = new Map();
      sink.reset(this.book.rows(this.depth));
      this.publishedRows = indexRows(this.book.rows(this.depth));
    }
  }

  attachTapeSink(sink: GridSink<TradePrint> | null): void {
    this.tapeSink = sink;
    if (sink !== null) {
      sink.reset(this.trades.newestFirst());
      this.tradesAdded = 0;
      this.evicted = [];
      this.tapeResetNeeded = false;
    }
  }

  /**
   * Consumes one frame. Called straight from the socket, so it does the least it can get away
   * with: no sorting, no diffing, no allocation beyond what the frame already cost to parse.
   */
  onFrame(frame: Frame): void {
    switch (frame.type) {
      case 'SNAPSHOT':
        this.book.applySnapshot(frame);
        this.bookDirty = true;
        this.dropTradesAfter(frame.seq);
        break;
      case 'DELTA':
        this.book.applyDelta(frame);
        this.bookDirty = true;
        break;
      case 'TRADES':
        for (const trade of frame.trades) {
          this.noteTrade(trade);
        }
        break;
      case 'STATE':
        this.depth = frame.depth;
        this.pendingState = frame;
        break;
      case 'ALERT':
        // Nothing emits these yet, and this shell has nowhere to put one. Ignoring an alert is
        // better than inventing a surface for it before the rules that raise it exist.
        break;
    }
    this.pendingPositionNanos = frame.sessionTimestampNanos;
  }

  private noteTrade(trade: TradePrint): void {
    const evicted = this.trades.push(trade);
    if (evicted !== undefined) {
      this.evicted.push(evicted);
    }
    this.tradesAdded++;
    if (this.tradesAdded >= this.trades.capacity) {
      // Everything the grid is showing has been replaced since the last paint. Rebuilding the
      // rows outright is cheaper than five thousand adds and five thousand removes, and it
      // keeps `evicted` from being the one unbounded structure in the file.
      this.tapeResetNeeded = true;
      this.evicted = [];
    }
  }

  /**
   * Drops prints the replay has rewound past.
   *
   * A backward seek re-sends messages that have already been on the tape, with the same `seq` —
   * and `seq` is the tape's row id. Left alone, AG Grid would be handed a duplicate id. The
   * comparison is against the snapshot's own seq, so a *resynchronising* snapshot (which always
   * arrives at or ahead of what we hold) leaves the tape untouched, and only an actual rewind
   * clears it.
   */
  private dropTradesAfter(seq: number): void {
    const newest = this.trades.newestFirst(1)[0];
    if (newest !== undefined && newest.seq > seq) {
      this.trades.clear();
      this.tradesAdded = 0;
      this.evicted = [];
      this.tapeResetNeeded = true;
    }
  }

  /** Starts the animation-frame pump. Idempotent. */
  start(): void {
    if (this.running) {
      return;
    }
    this.running = true;
    this.pump();
  }

  stop(): void {
    this.running = false;
    if (this.animationHandle !== null) {
      this.cancelFrame(this.animationHandle);
      this.animationHandle = null;
    }
  }

  private pump(): void {
    this.animationHandle = this.scheduleFrame(() => {
      this.animationHandle = null;
      if (!this.running) {
        return;
      }
      this.flush();
      this.pump();
    });
  }

  /**
   * Pushes everything accumulated since the last call into the grids and the store.
   *
   * Public so a test can drive one cycle without a paint. Doing nothing when nothing changed is
   * the common case and must stay cheap: a paused replay costs a handful of comparisons.
   */
  flush(): void {
    this.flushBook();
    this.flushTape();
    this.flushTransport();
  }

  private flushBook(): void {
    if (!this.bookDirty) {
      return;
    }
    this.bookDirty = false;
    const sink = this.bookSink;
    if (sink === null) {
      return;
    }
    const rows = this.book.rows(this.depth);
    const transaction: BookRowTransaction = diffBookRows(this.publishedRows, rows);
    if (
      transaction.add.length > 0 ||
      transaction.update.length > 0 ||
      transaction.remove.length > 0
    ) {
      sink.applyTransaction(transaction);
    }
    this.publishedRows = indexRows(rows);
  }

  private flushTape(): void {
    const sink = this.tapeSink;
    if (sink === null) {
      this.tradesAdded = 0;
      this.evicted = [];
      this.tapeResetNeeded = false;
      return;
    }
    if (this.tapeResetNeeded) {
      sink.reset(this.trades.newestFirst());
    } else if (this.tradesAdded > 0) {
      // Newest first, inserted at the top: the freshest print ends up at row 0.
      sink.applyTransaction({
        add: this.trades.newestFirst(this.tradesAdded),
        addIndex: 0,
        remove: this.evicted,
      });
    }
    this.tradesAdded = 0;
    this.evicted = [];
    this.tapeResetNeeded = false;
  }

  private flushTransport(): void {
    const state = this.pendingState;
    if (state !== null && state.type === 'STATE') {
      this.pendingState = null;
      this.pendingPositionNanos = null;
      this.lastPublishedPositionNanos = state.positionNanos;
      this.transport.applyStateFrame(state);
      return;
    }
    const position = this.pendingPositionNanos;
    if (position !== null && position !== this.lastPublishedPositionNanos) {
      this.pendingPositionNanos = null;
      this.lastPublishedPositionNanos = position;
      this.transport.setPosition(position);
    }
  }

  /** Forgets everything. For a disconnect, so a reconnect does not draw a stale book. */
  reset(): void {
    this.book.clear();
    this.trades.clear();
    this.publishedRows = new Map();
    this.bookDirty = true;
    this.tradesAdded = 0;
    this.evicted = [];
    this.tapeResetNeeded = true;
    this.pendingState = null;
    this.pendingPositionNanos = null;
    this.lastPublishedPositionNanos = -1;
  }
}
