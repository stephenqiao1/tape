import { create } from 'zustand';
import type { ConnectionState } from '../lib/replay-client';
import type { PlaybackState, StateFrame } from '../lib/protocol';
import type { Alert } from '../lib/alerts';
import type { SessionCost } from '../lib/cost';

/**
 * Transport state, and nothing else.
 *
 * **The book and the tape are deliberately not here.** At 1000x the server sends twenty frames a
 * second, each capable of moving every level and carrying five hundred prints. Putting that in
 * React state would mean a store write, a subscription notification and a reconciliation pass
 * per frame, to draw a grid that AG Grid can update directly through a transaction. The market
 * data lives in `market-feed.ts` as mutable objects outside React; this store holds only what a
 * human-facing control actually binds to.
 *
 * What is here changes at most sixty times a second and usually once: STATE frames arrive about
 * once a second, connection changes are rare, and the position is throttled to the animation
 * frame by the feed. Components subscribe with selectors so the millisecond clock re-rendering
 * does not re-render the speed selector.
 */

export interface SessionInfo {
  readonly sessionId: string;
  readonly symbol: string;
  /** ISO `yyyy-mm-dd`. */
  readonly sessionDate: string;
}

const DISCONNECTED: ConnectionState = {
  status: 'idle',
  attempt: 0,
  retryDelayMillis: null,
  closeCode: null,
  closeReason: null,
  stale: false,
  missedFrames: 0,
};

export interface ReplayStore {
  readonly connection: ConnectionState;
  /** Null until the first STATE frame; nothing can be commanded before then. */
  readonly session: SessionInfo | null;
  readonly playback: PlaybackState;
  readonly speed: number;
  readonly positionNanos: number;
  readonly firstTimestampNanos: number;
  readonly lastTimestampNanos: number;
  readonly seq: number;
  readonly messagesReplayed: number;
  readonly messagesPerSecond: number;
  readonly droppedFrames: number;
  readonly lagging: boolean;
  readonly depth: number;
  /** Malformed frames seen. Non-zero means something on the wire is wrong and worth looking at. */
  readonly protocolViolations: number;
  readonly lastViolation: string | null;

  /**
   * Surveillance alerts for the whole session, from the batch scan.
   *
   * Loaded once when the session becomes known and never during playback, so this lives in React
   * state without the objections that apply to the book: a few hundred rows written once.
   */
  readonly alerts: readonly Alert[];
  /** The alert a user last clicked, so the grid and the markers agree on what is selected. */
  readonly selectedAlertId: number | null;

  /**
   * What the session's narratives cost, or null before the summary has been fetched.
   *
   * Loaded once alongside the alerts and never during playback, for the same reason: it is a fact
   * about a finished narration run, not about where the replay has reached.
   */
  readonly sessionCost: SessionCost | null;

  applyStateFrame: (frame: StateFrame) => void;
  setPosition: (positionNanos: number) => void;
  setConnection: (connection: ConnectionState) => void;
  noteProtocolViolation: (reason: string) => void;
  setAlerts: (alerts: readonly Alert[]) => void;
  selectAlert: (id: number | null) => void;
  setSessionCost: (cost: SessionCost | null) => void;
  reset: () => void;
}

const INITIAL = {
  connection: DISCONNECTED,
  session: null,
  playback: 'STOPPED' as PlaybackState,
  speed: 1,
  positionNanos: 0,
  firstTimestampNanos: 0,
  lastTimestampNanos: 0,
  seq: 0,
  messagesReplayed: 0,
  messagesPerSecond: 0,
  droppedFrames: 0,
  lagging: false,
  depth: 10,
  protocolViolations: 0,
  lastViolation: null,
  alerts: [],
  selectedAlertId: null,
  sessionCost: null,
};

export const useReplayStore = create<ReplayStore>()((set) => ({
  ...INITIAL,

  applyStateFrame: (frame) => {
    set({
      session: {
        sessionId: frame.sessionId,
        symbol: frame.symbol,
        sessionDate: frame.sessionDate,
      },
      playback: frame.state,
      speed: frame.speed,
      positionNanos: frame.positionNanos,
      firstTimestampNanos: frame.firstTimestampNanos,
      lastTimestampNanos: frame.lastTimestampNanos,
      seq: frame.seq,
      messagesReplayed: frame.messagesReplayed,
      messagesPerSecond: frame.messagesPerSecond,
      droppedFrames: frame.droppedFrames,
      lagging: frame.lagging,
      depth: frame.depth,
    });
  },

  /**
   * Advances the clock between STATE frames.
   *
   * Every frame carries the position, but STATE only arrives about once a second. Without this
   * the session clock would tick once a second instead of running.
   */
  setPosition: (positionNanos) => {
    set({ positionNanos });
  },

  setConnection: (connection) => {
    set({ connection });
  },

  noteProtocolViolation: (reason) => {
    set((current) => ({
      protocolViolations: current.protocolViolations + 1,
      lastViolation: reason,
    }));
  },

  setAlerts: (alerts) => {
    set({ alerts });
  },

  selectAlert: (selectedAlertId) => {
    set({ selectedAlertId });
  },

  setSessionCost: (sessionCost) => {
    set({ sessionCost });
  },

  reset: () => {
    set(INITIAL);
  },
}));

/**
 * The store as a plain sink, for the feed to write through.
 *
 * The feed runs outside React and must not import a hook. `getState()` is Zustand's supported
 * way to reach a store from non-React code, and keeping it behind this interface means the feed
 * can be tested against a recording double with no store at all.
 */
export interface TransportSink {
  applyStateFrame(frame: StateFrame): void;
  setPosition(positionNanos: number): void;
}

export const storeTransportSink: TransportSink = {
  applyStateFrame: (frame) => {
    useReplayStore.getState().applyStateFrame(frame);
  },
  setPosition: (positionNanos) => {
    useReplayStore.getState().setPosition(positionNanos);
  },
};
