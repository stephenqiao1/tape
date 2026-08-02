import { MAX_SPEED, MIN_SPEED } from './replay-commands';

/**
 * Where to connect and what to ask for, read from the page's query string.
 *
 * A pure function of a string rather than something that reaches for `window`, so it is
 * testable and so the defaults are visible in one place. The engine serves HTTP on 8080 while
 * the Vite dev server is on 5173, which is also the origin the engine allow-lists, so a
 * different host is the exception and lives behind `?api=`.
 */

export interface AppConfig {
  /** e.g. `http://localhost:8080`, no trailing slash. */
  readonly apiBaseUrl: string;
  readonly symbol: string;
  /** ISO `yyyy-mm-dd`. */
  readonly sessionDate: string;
  readonly speed: number;
  readonly depth: number;
  readonly autoplay: boolean;
}

export const DEFAULT_CONFIG: AppConfig = {
  apiBaseUrl: 'http://localhost:8080',
  // The session `scripts/fetch-data.sh` downloads and `LoadRunner` ingests.
  symbol: 'AAPL',
  sessionDate: '2012-06-21',
  speed: 1,
  depth: 10,
  // The viewer opens paused: a shell that starts racing before anyone has pressed anything is
  // hard to read and impossible to reason about. `websocat` gets the opposite default, and for
  // the opposite reason.
  autoplay: false,
};

const MAX_DEPTH = 50;

function clamp(value: number, low: number, high: number): number {
  return Math.min(high, Math.max(low, value));
}

function readNumber(params: URLSearchParams, key: string, fallback: number): number {
  const raw = params.get(key);
  if (raw === null) {
    return fallback;
  }
  const value = Number(raw);
  return Number.isFinite(value) ? value : fallback;
}

export function readConfig(search: string): AppConfig {
  const params = new URLSearchParams(search);
  const apiBaseUrl = (params.get('api') ?? DEFAULT_CONFIG.apiBaseUrl).replace(/\/+$/, '');
  return {
    apiBaseUrl,
    symbol: params.get('symbol') ?? DEFAULT_CONFIG.symbol,
    sessionDate: params.get('date') ?? DEFAULT_CONFIG.sessionDate,
    // Clamped rather than passed through: the server rejects an out-of-range speed by closing
    // the socket, and a typo in a query string should not look like the engine is down.
    speed: clamp(readNumber(params, 'speed', DEFAULT_CONFIG.speed), MIN_SPEED, MAX_SPEED),
    depth: Math.trunc(clamp(readNumber(params, 'depth', DEFAULT_CONFIG.depth), 1, MAX_DEPTH)),
    autoplay: params.get('autoplay') === 'true',
  };
}

/** The replay socket URL for a config. `http` becomes `ws`, `https` becomes `wss`. */
export function replayWebSocketUrl(config: AppConfig): string {
  const base = config.apiBaseUrl.replace(/^http/, 'ws');
  const path = `/ws/replay/${encodeURIComponent(config.symbol)}/${encodeURIComponent(config.sessionDate)}`;
  const query = new URLSearchParams({
    speed: String(config.speed),
    depth: String(config.depth),
    autoplay: String(config.autoplay),
  });
  return `${base}${path}?${query.toString()}`;
}
