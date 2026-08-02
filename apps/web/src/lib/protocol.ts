/**
 * The replay wire protocol, as specified in `docs/protocol.md`.
 *
 * Hand-written rather than generated: the server encoder is hand-written too
 * (`JsonFrameCodec`), for the same reason — a wire format that is the accidental shape of a
 * record changes whenever someone renames a field. These types are the client half of the
 * same contract and are checked against the document's examples in `protocol.test.ts`.
 *
 * ## Numbers
 *
 * Every price, size and timestamp is an integer, and every one of them fits exactly in a
 * JavaScript number. The largest value the protocol carries is a session timestamp:
 * nanoseconds after midnight, so below 86,400,000,000,000 — about 8.6e13, comfortably under
 * `Number.MAX_SAFE_INTEGER` (9.007e15). No BigInt is needed and none is used; a `bigint` here
 * would cost conversions on the hot path to buy precision that is not at risk.
 *
 * Prices are ticks of 1/10000 of a dollar and are never divided in this file. See
 * `format.ts` for display, which does integer arithmetic for the same reason.
 */

/** The side that *initiated* a trade. The server has already flipped LOBSTER's resting side. */
export type Side = 'BUY' | 'SELL';

export type PlaybackState = 'STOPPED' | 'PLAYING' | 'PAUSED';

export type AlertSeverity = 'INFO' | 'WARNING' | 'CRITICAL';

export type FrameType = 'SNAPSHOT' | 'DELTA' | 'TRADES' | 'ALERT' | 'STATE';

/** One aggregate price level. `shares` is the total displayed size at `priceTicks`. */
export interface BookLevel {
  readonly priceTicks: number;
  readonly shares: number;
}

/** What every frame carries: where it sits in the stream, and where the replay stands. */
export interface FrameEnvelope {
  /** Strictly increasing per connection. A gap means frames were dropped — see `docs/protocol.md` §6. */
  readonly frameSeq: number;
  /** Nanoseconds after midnight. Not wall-clock time; it goes *down* after a backward seek. */
  readonly sessionTimestampNanos: number;
}

export interface SnapshotFrame extends FrameEnvelope {
  readonly type: 'SNAPSHOT';
  readonly seq: number;
  readonly depth: number;
  /** Best (highest) first. May be empty. */
  readonly bids: readonly BookLevel[];
  /** Best (lowest) first. May be empty. */
  readonly asks: readonly BookLevel[];
}

/**
 * One level's new size. Absolute, not incremental: a client *sets* the level, so applying the
 * same delta twice leaves the same book as applying it once.
 *
 * `shares === 0` means "this price is no longer in your view" — which is not the same as "the
 * level was emptied": a level pushed out of the top N by better prices also leaves the window.
 * For a client that only holds N levels the two are indistinguishable and interchangeable.
 */
export interface LevelUpdate {
  readonly side: Side;
  readonly priceTicks: number;
  readonly shares: number;
}

export interface DeltaFrame extends FrameEnvelope {
  readonly type: 'DELTA';
  readonly seq: number;
  /** Messages applied to produce this frame. Usually far more than `changes.length`. */
  readonly messages: number;
  /** Bids first, best price first, then asks. Never empty. */
  readonly changes: readonly LevelUpdate[];
}

export interface TradePrint {
  readonly seq: number;
  /** The message's own timestamp, not the frame's. */
  readonly timestampNanos: number;
  readonly priceTicks: number;
  readonly shares: number;
  /** Already flipped to the initiating side. Signed flow is `BUY ? +shares : -shares`. */
  readonly aggressorSide: Side;
  /** A non-displayed execution. Real volume, but it moves no visible level. */
  readonly hidden: boolean;
}

export interface TradesFrame extends FrameEnvelope {
  readonly type: 'TRADES';
  /** Prints dropped to honour the server's per-frame cap. Never silent. */
  readonly omitted: number;
  /** Oldest first. Never empty. */
  readonly trades: readonly TradePrint[];
}

export interface AlertFrame extends FrameEnvelope {
  readonly type: 'ALERT';
  readonly seq: number;
  readonly rule: string;
  readonly severity: AlertSeverity;
  readonly summary: string;
}

export interface StateFrame extends FrameEnvelope {
  readonly type: 'STATE';
  readonly sessionId: string;
  readonly symbol: string;
  /** ISO `yyyy-mm-dd`. A date, not an instant — LOBSTER does not state the zone of midnight. */
  readonly sessionDate: string;
  readonly state: PlaybackState;
  readonly speed: number;
  readonly positionNanos: number;
  readonly firstTimestampNanos: number;
  readonly lastTimestampNanos: number;
  readonly seq: number;
  readonly messagesReplayed: number;
  /** Messages per second of *wall-clock* time, over the window since the previous STATE frame. */
  readonly messagesPerSecond: number;
  readonly droppedFrames: number;
  readonly lagging: boolean;
  readonly tickIntervalNanos: number;
  readonly depth: number;
}

export type Frame = SnapshotFrame | DeltaFrame | TradesFrame | AlertFrame | StateFrame;

/**
 * The outcome of reading one WebSocket message.
 *
 * Three cases, not two, because "a frame type this build does not know" and "a frame that
 * violates the contract" call for opposite responses. The protocol requires a client to ignore
 * an unrecognised `type` so that ALERT could ship before anything emitted it; a malformed
 * SNAPSHOT, by contrast, means the book cannot be trusted and somebody needs to hear about it.
 */
export type FrameParseResult =
  | { readonly kind: 'frame'; readonly frame: Frame }
  | { readonly kind: 'ignored'; readonly frameType: string }
  | { readonly kind: 'malformed'; readonly reason: string };

class MalformedFrameError extends Error {}

function fail(reason: string): never {
  throw new MalformedFrameError(reason);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * A finite number. `Number.isFinite` rejects NaN and both infinities, which JSON cannot carry
 * anyway but a hostile or broken peer could imply via a huge literal.
 */
function requireNumber(source: Record<string, unknown>, key: string): number {
  const value = source[key];
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    return fail(`${key} must be a finite number, got ${JSON.stringify(value)}`);
  }
  return value;
}

function requireInteger(source: Record<string, unknown>, key: string): number {
  const value = requireNumber(source, key);
  if (!Number.isSafeInteger(value)) {
    return fail(`${key} must be a safe integer, got ${String(value)}`);
  }
  return value;
}

function requireString(source: Record<string, unknown>, key: string): string {
  const value = source[key];
  if (typeof value !== 'string') {
    return fail(`${key} must be a string, got ${JSON.stringify(value)}`);
  }
  return value;
}

function requireBoolean(source: Record<string, unknown>, key: string): boolean {
  const value = source[key];
  if (typeof value !== 'boolean') {
    return fail(`${key} must be a boolean, got ${JSON.stringify(value)}`);
  }
  return value;
}

function requireArray(source: Record<string, unknown>, key: string): readonly unknown[] {
  const value = source[key];
  if (!Array.isArray(value)) {
    return fail(`${key} must be an array, got ${JSON.stringify(value)}`);
  }
  return value;
}

function requireObjectAt(
  values: readonly unknown[],
  index: number,
  what: string,
): Record<string, unknown> {
  const value = values[index];
  if (!isRecord(value)) {
    return fail(`${what}[${String(index)}] must be an object`);
  }
  return value;
}

function requireSide(source: Record<string, unknown>, key: string): Side {
  const value = requireString(source, key);
  if (value !== 'BUY' && value !== 'SELL') {
    return fail(`${key} must be BUY or SELL, got ${value}`);
  }
  return value;
}

function requirePlaybackState(source: Record<string, unknown>, key: string): PlaybackState {
  const value = requireString(source, key);
  if (value !== 'STOPPED' && value !== 'PLAYING' && value !== 'PAUSED') {
    return fail(`${key} must be STOPPED, PLAYING or PAUSED, got ${value}`);
  }
  return value;
}

function requireSeverity(source: Record<string, unknown>, key: string): AlertSeverity {
  const value = requireString(source, key);
  if (value !== 'INFO' && value !== 'WARNING' && value !== 'CRITICAL') {
    return fail(`${key} must be INFO, WARNING or CRITICAL, got ${value}`);
  }
  return value;
}

function readLevels(source: Record<string, unknown>, key: string): BookLevel[] {
  const raw = requireArray(source, key);
  const levels: BookLevel[] = new Array<BookLevel>(raw.length);
  for (let i = 0; i < raw.length; i++) {
    const level = requireObjectAt(raw, i, key);
    levels[i] = {
      priceTicks: requireInteger(level, 'priceTicks'),
      shares: requireInteger(level, 'shares'),
    };
  }
  return levels;
}

/**
 * Reads one WebSocket text message.
 *
 * Never throws: a transport callback that throws loses the message and, depending on the
 * runtime, the handler. Every failure comes back as a value the caller can log or count.
 */
export function parseFrame(raw: string): FrameParseResult {
  let value: unknown;
  try {
    value = JSON.parse(raw) as unknown;
  } catch (error) {
    return {
      kind: 'malformed',
      reason: `not JSON: ${error instanceof Error ? error.message : 'unknown'}`,
    };
  }
  if (!isRecord(value)) {
    return { kind: 'malformed', reason: 'frame must be a JSON object' };
  }
  const frameType = value['type'];
  if (typeof frameType !== 'string') {
    return { kind: 'malformed', reason: 'frame has no string type' };
  }

  try {
    switch (frameType) {
      case 'SNAPSHOT':
        return { kind: 'frame', frame: readSnapshot(value) };
      case 'DELTA':
        return { kind: 'frame', frame: readDelta(value) };
      case 'TRADES':
        return { kind: 'frame', frame: readTrades(value) };
      case 'ALERT':
        return { kind: 'frame', frame: readAlert(value) };
      case 'STATE':
        return { kind: 'frame', frame: readState(value) };
      default:
        // Forward compatibility is a protocol requirement, not politeness: a sixth frame type
        // must not stop an older client from rendering the five it does understand.
        return { kind: 'ignored', frameType };
    }
  } catch (error) {
    if (error instanceof MalformedFrameError) {
      return { kind: 'malformed', reason: `${frameType}: ${error.message}` };
    }
    throw error;
  }
}

function readEnvelope(source: Record<string, unknown>): FrameEnvelope {
  return {
    frameSeq: requireInteger(source, 'frameSeq'),
    sessionTimestampNanos: requireInteger(source, 'sessionTimestampNanos'),
  };
}

function readSnapshot(source: Record<string, unknown>): SnapshotFrame {
  return {
    ...readEnvelope(source),
    type: 'SNAPSHOT',
    seq: requireInteger(source, 'seq'),
    depth: requireInteger(source, 'depth'),
    bids: readLevels(source, 'bids'),
    asks: readLevels(source, 'asks'),
  };
}

function readDelta(source: Record<string, unknown>): DeltaFrame {
  const raw = requireArray(source, 'changes');
  const changes: LevelUpdate[] = new Array<LevelUpdate>(raw.length);
  for (let i = 0; i < raw.length; i++) {
    const change = requireObjectAt(raw, i, 'changes');
    changes[i] = {
      side: requireSide(change, 'side'),
      priceTicks: requireInteger(change, 'priceTicks'),
      shares: requireInteger(change, 'shares'),
    };
  }
  return {
    ...readEnvelope(source),
    type: 'DELTA',
    seq: requireInteger(source, 'seq'),
    messages: requireInteger(source, 'messages'),
    changes,
  };
}

function readTrades(source: Record<string, unknown>): TradesFrame {
  const raw = requireArray(source, 'trades');
  const trades: TradePrint[] = new Array<TradePrint>(raw.length);
  for (let i = 0; i < raw.length; i++) {
    const trade = requireObjectAt(raw, i, 'trades');
    trades[i] = {
      seq: requireInteger(trade, 'seq'),
      timestampNanos: requireInteger(trade, 'timestampNanos'),
      priceTicks: requireInteger(trade, 'priceTicks'),
      shares: requireInteger(trade, 'shares'),
      aggressorSide: requireSide(trade, 'aggressorSide'),
      hidden: requireBoolean(trade, 'hidden'),
    };
  }
  return {
    ...readEnvelope(source),
    type: 'TRADES',
    omitted: requireInteger(source, 'omitted'),
    trades,
  };
}

function readAlert(source: Record<string, unknown>): AlertFrame {
  return {
    ...readEnvelope(source),
    type: 'ALERT',
    seq: requireInteger(source, 'seq'),
    rule: requireString(source, 'rule'),
    severity: requireSeverity(source, 'severity'),
    summary: requireString(source, 'summary'),
  };
}

function readState(source: Record<string, unknown>): StateFrame {
  return {
    ...readEnvelope(source),
    type: 'STATE',
    sessionId: requireString(source, 'sessionId'),
    symbol: requireString(source, 'symbol'),
    sessionDate: requireString(source, 'sessionDate'),
    state: requirePlaybackState(source, 'state'),
    // The one non-integer in the protocol: a ratio, not money.
    speed: requireNumber(source, 'speed'),
    positionNanos: requireInteger(source, 'positionNanos'),
    firstTimestampNanos: requireInteger(source, 'firstTimestampNanos'),
    lastTimestampNanos: requireInteger(source, 'lastTimestampNanos'),
    seq: requireInteger(source, 'seq'),
    messagesReplayed: requireInteger(source, 'messagesReplayed'),
    messagesPerSecond: requireInteger(source, 'messagesPerSecond'),
    droppedFrames: requireInteger(source, 'droppedFrames'),
    lagging: requireBoolean(source, 'lagging'),
    tickIntervalNanos: requireInteger(source, 'tickIntervalNanos'),
    depth: requireInteger(source, 'depth'),
  };
}
