import { parseFrame, type Frame } from './protocol';

/**
 * The WebSocket half of the replay protocol: connect, read frames, reconnect when the socket
 * dies, and say out loud what state the connection is in.
 *
 * The socket is behind a factory rather than constructed inline. That is not ceremony — it is
 * the only way to test reconnect behaviour deterministically, and the same reasoning that put
 * the engine's clock behind a port. A test drives a fake socket and fake timers and asserts
 * exact backoff delays; nothing waits.
 */

export type ConnectionStatus =
  /** Never connected, and not trying. */
  | 'idle'
  /** A socket is open but has not completed its handshake. */
  | 'connecting'
  /** Connected and receiving. */
  | 'open'
  /** Disconnected, with a retry scheduled. */
  | 'reconnecting'
  /** Closed by the caller. No retry will happen. */
  | 'closed';

export interface ConnectionState {
  readonly status: ConnectionStatus;
  /** Consecutive failed attempts. Zero while connected. */
  readonly attempt: number;
  /** Delay before the scheduled retry, or `null` when none is pending. */
  readonly retryDelayMillis: number | null;
  /** Close code from the last close, if the server sent one. See `docs/protocol.md` §1. */
  readonly closeCode: number | null;
  readonly closeReason: string | null;
  /**
   * True when a `frameSeq` gap was seen and no SNAPSHOT has arrived since.
   *
   * The whole client-side backpressure protocol: a gap means the server discarded frames this
   * client was too slow to read, so the book on screen is behind. It clears the moment the
   * resynchronising snapshot lands.
   */
  readonly stale: boolean;
  /** Frames known to have been skipped, summed over the life of this connection. */
  readonly missedFrames: number;
}

const INITIAL_STATE: ConnectionState = {
  status: 'idle',
  attempt: 0,
  retryDelayMillis: null,
  closeCode: null,
  closeReason: null,
  stale: false,
  missedFrames: 0,
};

/** What a socket implementation must offer. Small on purpose: everything else is the caller's. */
export interface ReplaySocket {
  close(): void;
}

export interface ReplaySocketListeners {
  readonly onOpen: () => void;
  readonly onMessage: (data: string) => void;
  readonly onClose: (code: number, reason: string) => void;
  readonly onError: () => void;
}

export type ReplaySocketFactory = (url: string, listeners: ReplaySocketListeners) => ReplaySocket;

export interface ReplayClientHandlers {
  /** A well-formed frame of a type this build understands. */
  readonly onFrame: (frame: Frame) => void;
  readonly onConnectionState: (state: ConnectionState) => void;
  /**
   * A message that is not a frame this client can trust.
   *
   * Separate from `onFrame` because it must not be silent: a malformed SNAPSHOT means the book
   * on screen cannot be relied on, and swallowing it would leave a wrong ladder looking right.
   * A frame of an *unknown type* is not a violation and never arrives here — the protocol
   * requires clients to ignore those.
   */
  readonly onProtocolViolation: (reason: string) => void;
}

export interface BackoffOptions {
  readonly baseMillis: number;
  readonly maxMillis: number;
}

export const DEFAULT_BACKOFF: BackoffOptions = { baseMillis: 250, maxMillis: 10_000 };

/**
 * Exponential backoff with equal jitter.
 *
 * Doubling alone synchronises every client that lost a connection at the same moment — they all
 * come back at the same instant and knock the server over again. Jitter spreads them. It is
 * *equal* jitter rather than full jitter so the delay keeps a floor: full jitter can return
 * nearly zero, which on a server that is refusing connections is a retry storm with extra steps.
 *
 * @param attempt consecutive failures so far, starting at 0 for the first retry.
 */
export function backoffDelayMillis(
  attempt: number,
  random: () => number = Math.random,
  options: BackoffOptions = DEFAULT_BACKOFF,
): number {
  const exponential = Math.min(options.maxMillis, options.baseMillis * 2 ** Math.max(0, attempt));
  const half = exponential / 2;
  return Math.round(half + random() * half);
}

/** The browser socket. Wraps the DOM events into the listener shape the client wants. */
export const browserSocketFactory: ReplaySocketFactory = (url, listeners) => {
  const socket = new WebSocket(url);
  socket.onopen = () => {
    listeners.onOpen();
  };
  socket.onmessage = (event: MessageEvent<unknown>) => {
    // The protocol is one JSON object per text message. A binary frame would mean the server
    // switched codecs without telling us, which is a violation rather than something to decode.
    if (typeof event.data === 'string') {
      listeners.onMessage(event.data);
    }
  };
  socket.onclose = (event: CloseEvent) => {
    listeners.onClose(event.code, event.reason);
  };
  socket.onerror = () => {
    listeners.onError();
  };
  return {
    close: () => {
      socket.close();
    },
  };
};

export interface ReplayClientOptions {
  readonly url: string;
  readonly handlers: ReplayClientHandlers;
  readonly socketFactory?: ReplaySocketFactory;
  readonly random?: () => number;
  readonly backoff?: BackoffOptions;
}

export class ReplayClient {
  private readonly url: string;
  private readonly handlers: ReplayClientHandlers;
  private readonly socketFactory: ReplaySocketFactory;
  private readonly random: () => number;
  private readonly backoff: BackoffOptions;

  private socket: ReplaySocket | null = null;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private state: ConnectionState = INITIAL_STATE;
  private disposed = false;

  /**
   * The `frameSeq` this connection expects next, or 0 before the first frame.
   *
   * Reset on every open: one connection is one replay, so a reconnect gets a fresh replay whose
   * frames start at 1 again. Carrying the old expectation across would report a gap on every
   * reconnect and never clear it.
   *
   * That the replay is genuinely new is also why a reconnect starts at the session open with the
   * speed from the URL; putting the viewer back where it was is
   * {@link import('./replay-resume').ReplayResumer}'s job, not this class's.
   */
  private expectedFrameSeq = 0;

  constructor(options: ReplayClientOptions) {
    this.url = options.url;
    this.handlers = options.handlers;
    this.socketFactory = options.socketFactory ?? browserSocketFactory;
    this.random = options.random ?? Math.random;
    this.backoff = options.backoff ?? DEFAULT_BACKOFF;
  }

  get connectionState(): ConnectionState {
    return this.state;
  }

  /** Opens the connection. Safe to call once; later calls while open are ignored. */
  connect(): void {
    if (this.disposed || this.socket !== null) {
      return;
    }
    this.openSocket();
  }

  /** Closes for good. No retry is scheduled and none that is pending will fire. */
  close(): void {
    this.disposed = true;
    this.cancelRetry();
    this.closeSocket();
    this.publish({ status: 'closed', attempt: 0, retryDelayMillis: null });
  }

  private openSocket(): void {
    this.publish({ status: 'connecting', retryDelayMillis: null });
    this.expectedFrameSeq = 0;
    this.socket = this.socketFactory(this.url, {
      onOpen: () => {
        this.publish({
          status: 'open',
          attempt: 0,
          retryDelayMillis: null,
          closeCode: null,
          closeReason: null,
        });
      },
      onMessage: (data) => {
        this.receive(data);
      },
      onClose: (code, reason) => {
        this.socket = null;
        this.scheduleRetry(code, reason);
      },
      onError: () => {
        // A WebSocket error event carries no detail by design (it would leak cross-origin
        // information). The close event that follows carries the code, so the reconnect
        // decision is made there and this only exists to keep the handler from being unset.
      },
    });
  }

  private receive(data: string): void {
    const result = parseFrame(data);
    switch (result.kind) {
      case 'malformed':
        this.handlers.onProtocolViolation(result.reason);
        return;
      case 'ignored':
        // A frame type from a newer server. Ignoring it is required, not merely tolerated.
        return;
      case 'frame':
        this.acceptFrame(result.frame);
        return;
    }
  }

  private acceptFrame(frame: Frame): void {
    if (this.expectedFrameSeq !== 0 && frame.frameSeq !== this.expectedFrameSeq) {
      const missed = frame.frameSeq - this.expectedFrameSeq;
      // A backwards or repeated frameSeq is not a drop; it is a server that broke its own
      // monotonicity guarantee, and it must not quietly decrement the missed-frame count.
      if (missed > 0) {
        this.publish({ stale: true, missedFrames: this.state.missedFrames + missed });
      } else {
        this.handlers.onProtocolViolation(
          `frameSeq went backwards: expected ${String(this.expectedFrameSeq)}, got ${String(frame.frameSeq)}`,
        );
      }
    }
    this.expectedFrameSeq = frame.frameSeq + 1;

    if (frame.type === 'SNAPSHOT' && this.state.stale) {
      // The resynchronising snapshot the protocol promises after a drop. The book is whole again.
      this.publish({ stale: false });
    }
    this.handlers.onFrame(frame);
  }

  private scheduleRetry(code: number, reason: string): void {
    if (this.disposed) {
      return;
    }
    const attempt = this.state.attempt;
    const delay = backoffDelayMillis(attempt, this.random, this.backoff);
    this.publish({
      status: 'reconnecting',
      attempt: attempt + 1,
      retryDelayMillis: delay,
      closeCode: code,
      closeReason: reason,
    });
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null;
      if (!this.disposed) {
        this.openSocket();
      }
    }, delay);
  }

  private cancelRetry(): void {
    if (this.retryTimer !== null) {
      clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
  }

  private closeSocket(): void {
    if (this.socket !== null) {
      const socket = this.socket;
      // Null it first: close() drives onClose synchronously in some implementations, and a
      // retry scheduled from a close we asked for would reconnect a client that was disposed.
      this.socket = null;
      socket.close();
    }
  }

  private publish(change: Partial<ConnectionState>): void {
    this.state = { ...this.state, ...change };
    this.handlers.onConnectionState(this.state);
  }
}
