import type { PlaybackState } from './protocol';

/**
 * The REST control half of the protocol (`docs/protocol.md` §7).
 *
 * A WebSocket is not addressable from an HTTP request, so the replay is named on connect and
 * commands are sent to that name. The id arrives in the first STATE frame, which is why nothing
 * here can be called before one has been received.
 */

/** Slowest and fastest the server accepts. It rejects anything outside, rather than clamping. */
export const MIN_SPEED = 0.1;
export const MAX_SPEED = 1000;

export type ReplayCommand =
  | { readonly command: 'play' }
  | { readonly command: 'pause' }
  | { readonly command: 'seek'; readonly timestampNanos: number }
  | { readonly command: 'setSpeed'; readonly speed: number }
  | { readonly command: 'step'; readonly messages: number };

/** The body of a 202, mirroring a STATE frame minus the frame envelope. */
export interface ReplayStateView {
  readonly sessionId: string;
  readonly symbol: string;
  readonly sessionDate: string;
  readonly state: PlaybackState;
  readonly speed: number;
  readonly positionNanos: number;
  readonly firstTimestampNanos: number;
  readonly lastTimestampNanos: number;
  readonly seq: number;
  readonly messagesReplayed: number;
  readonly messagesPerSecond: number;
  readonly droppedFrames: number;
  readonly lagging: boolean;
  readonly frameSeq: number;
}

export type CommandOutcome =
  /**
   * Queued. Note the wording: the server applies commands on the replay's own tick thread, so
   * this is an acknowledgement, not a result. The authoritative outcome arrives moments later
   * as a STATE frame on the socket — which is why callers here must not optimistically set
   * playback state from `state`.
   */
  | { readonly kind: 'accepted'; readonly state: ReplayStateView | null }
  /** 400 (bad argument), 404 (no such replay), 429 (commanded faster than it ticks), or worse. */
  | { readonly kind: 'rejected'; readonly status: number; readonly message: string }
  /** The request never reached the server. */
  | { readonly kind: 'unreachable'; readonly message: string };

export type FetchLike = (input: string, init: RequestInit) => Promise<Response>;

export interface CommandTransport {
  /** e.g. `http://localhost:8080`. No trailing slash. */
  readonly baseUrl: string;
  readonly fetchImpl?: FetchLike;
}

export async function sendCommand(
  transport: CommandTransport,
  sessionId: string,
  command: ReplayCommand,
): Promise<CommandOutcome> {
  const send = transport.fetchImpl ?? ((input: string, init: RequestInit) => fetch(input, init));
  const url = `${transport.baseUrl}/api/replay/${encodeURIComponent(sessionId)}/command`;

  let response: Response;
  try {
    response = await send(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(command),
    });
  } catch (error) {
    return {
      kind: 'unreachable',
      message: error instanceof Error ? error.message : 'request failed',
    };
  }

  if (!response.ok) {
    // The server answers errors as a problem detail; its body is worth surfacing verbatim
    // rather than replaced with a generic message, because 400s here name the offending field.
    const message = await readMessage(response);
    return { kind: 'rejected', status: response.status, message };
  }

  let state: ReplayStateView | null = null;
  try {
    state = (await response.json()) as ReplayStateView;
  } catch {
    // A 202 with an unreadable body is still an accepted command; the STATE frame is what the
    // UI actually reacts to, so this is not worth failing the call over.
    state = null;
  }
  return { kind: 'accepted', state };
}

async function readMessage(response: Response): Promise<string> {
  try {
    const text = await response.text();
    if (text.length === 0) {
      return `HTTP ${String(response.status)}`;
    }
    try {
      const parsed: unknown = JSON.parse(text);
      if (typeof parsed === 'object' && parsed !== null && 'message' in parsed) {
        const { message } = parsed;
        if (typeof message === 'string') {
          return message;
        }
      }
    } catch {
      // Not JSON. The raw text is the best available description.
    }
    return text;
  } catch {
    return `HTTP ${String(response.status)}`;
  }
}
