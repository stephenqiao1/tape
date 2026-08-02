/**
 * Surveillance alerts, as `GET /api/alerts/{symbol}/{date}` serves them.
 *
 * These come from the batch scan, not from the live replay. Only a scan that started at the open
 * has seen the whole session; a replay a user seeked into has detectors with no history, and
 * markers drawn from it would depend on where they happened to jump.
 *
 * Whole-session and unpaged on purpose: the markers are a picture of the entire day, and a client
 * holding a filtered subset could not draw the bar. A session is a few hundred alerts.
 */

export type DetectorName =
  'layering' | 'spoofing' | 'quote-stuffing' | 'momentum-ignition' | 'marking-the-close';

export type AlertSeverity = 'INFO' | 'WARNING' | 'CRITICAL';

/**
 * The evidence payload.
 *
 * Deliberately loose: the shape differs per detector and is the Java record's shape. The grid
 * shows the summary and the span; anything reading individual fields should narrow on `detector`
 * first. Typing all five variants here would be a second copy of the server's records, free to
 * drift from them, for a view that does not read them field by field.
 */
export type AlertEvidence = Readonly<Record<string, unknown>>;

/**
 * Whether an alert has an explanation, and if not, why.
 *
 * `UNAVAILABLE` is a state to render, not an absence to hide: it means a narration run looked at
 * this alert and something went wrong, which is a different fact from an alert nothing has looked
 * at (those arrive with no `narrative` field at all).
 */
export type NarrativeStatus = 'GENERATED' | 'CACHED' | 'UNAVAILABLE';

/**
 * The generated explanation and what it cost.
 *
 * Everything above this on an `Alert` was computed by a deterministic rule and does not depend on
 * a model. This part does, which is why its provenance travels with it — a reviewer weighing a
 * sentence should be able to see which model wrote it without leaving the row.
 */
export interface AlertNarrative {
  readonly status: NarrativeStatus;
  /** Empty when unavailable. */
  readonly text: string;
  /** Why there is no text. Empty otherwise. */
  readonly detail: string;
  readonly provider: string;
  readonly model: string;
  readonly tier: string;
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly latencyMillis: number;
  /** Millionths of a currency unit. Integer money — never divided in the client except to format. */
  readonly costMicros: number;
  readonly billed: boolean;
}

export interface Alert {
  readonly id: number;
  readonly detector: DetectorName;
  readonly severity: AlertSeverity;
  /** First message of the implicated activity. */
  readonly seqStart: number;
  readonly seqEnd: number;
  /** When the pattern began. This is what a viewer seeks to — the end is the end of the story. */
  readonly timestampStartNanos: number;
  readonly timestampEndNanos: number;
  readonly summary: string;
  readonly evidence: AlertEvidence;
  /** Absent when no narration run has looked at this alert. */
  readonly narrative?: AlertNarrative;
}

const DETECTORS: ReadonlySet<string> = new Set<DetectorName>([
  'layering',
  'spoofing',
  'quote-stuffing',
  'momentum-ignition',
  'marking-the-close',
]);

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * Reads one alert, or null if it is not one this build understands.
 *
 * Skipping rather than throwing: a sixth detector shipped on the server must not stop the viewer
 * rendering the five it knows, which is the same forward-compatibility rule the frame protocol
 * follows.
 */
function readAlert(value: unknown): Alert | null {
  if (!isRecord(value)) {
    return null;
  }
  const detector = value['detector'];
  if (typeof detector !== 'string' || !DETECTORS.has(detector)) {
    return null;
  }
  const numbers = ['id', 'seqStart', 'seqEnd', 'timestampStartNanos', 'timestampEndNanos'] as const;
  for (const key of numbers) {
    if (typeof value[key] !== 'number' || !Number.isFinite(value[key])) {
      return null;
    }
  }
  const severity = value['severity'];
  if (severity !== 'INFO' && severity !== 'WARNING' && severity !== 'CRITICAL') {
    return null;
  }
  const narrative = readNarrative(value['narrative']);
  return {
    id: value['id'] as number,
    // Checked against DETECTORS above; the cast is the narrowing that check already proved.
    detector: detector as DetectorName,
    severity,
    seqStart: value['seqStart'] as number,
    seqEnd: value['seqEnd'] as number,
    timestampStartNanos: value['timestampStartNanos'] as number,
    timestampEndNanos: value['timestampEndNanos'] as number,
    summary: typeof value['summary'] === 'string' ? value['summary'] : '',
    evidence: isRecord(value['evidence']) ? value['evidence'] : {},
    // `exactOptionalPropertyTypes` is on, so the key is omitted rather than set to undefined —
    // "nothing has looked at this alert" and "the field exists but is empty" are different states.
    ...(narrative === null ? {} : { narrative }),
  };
}

function readNumberOr(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function readStringOr(value: unknown, fallback: string): string {
  return typeof value === 'string' ? value : fallback;
}

/**
 * Reads a narrative, or null when the alert carries none.
 *
 * Tolerant of missing fields rather than rejecting the whole alert. A narrative is the least
 * important thing on the row — everything else was computed by a rule — so a server that grew a
 * field or dropped one must not cost the reviewer the alert.
 */
function readNarrative(value: unknown): AlertNarrative | null {
  if (!isRecord(value)) {
    return null;
  }
  const status = value['status'];
  if (status !== 'GENERATED' && status !== 'CACHED' && status !== 'UNAVAILABLE') {
    return null;
  }
  return {
    status,
    text: readStringOr(value['text'], ''),
    detail: readStringOr(value['detail'], ''),
    provider: readStringOr(value['provider'], ''),
    model: readStringOr(value['model'], ''),
    tier: readStringOr(value['tier'], ''),
    inputTokens: readNumberOr(value['inputTokens'], 0),
    outputTokens: readNumberOr(value['outputTokens'], 0),
    latencyMillis: readNumberOr(value['latencyMillis'], 0),
    costMicros: readNumberOr(value['costMicros'], 0),
    billed: value['billed'] === true,
  };
}

export type FetchLike = (input: string) => Promise<Response>;

export interface AlertQuery {
  readonly baseUrl: string;
  readonly symbol: string;
  /** ISO `yyyy-mm-dd`. */
  readonly sessionDate: string;
  readonly fetchImpl?: FetchLike;
}

/**
 * Every alert for a session.
 *
 * Returns an empty list rather than throwing when the session has never been scanned — that is a
 * normal state, not an error, and a viewer with no alerts should still show a book.
 */
export async function fetchAlerts(query: AlertQuery): Promise<Alert[]> {
  const get = query.fetchImpl ?? ((input: string) => fetch(input));
  const url = `${query.baseUrl}/api/alerts/${encodeURIComponent(query.symbol)}/${encodeURIComponent(query.sessionDate)}`;

  const response = await get(url);
  if (!response.ok) {
    throw new Error(`alerts request failed: HTTP ${String(response.status)}`);
  }
  const body: unknown = await response.json();
  if (!Array.isArray(body)) {
    throw new Error('alerts response was not an array');
  }
  const alerts: Alert[] = [];
  for (const entry of body) {
    const alert = readAlert(entry);
    if (alert !== null) {
      alerts.push(alert);
    }
  }
  return alerts;
}

/**
 * Where an alert sits along the session, as a fraction from 0 to 1.
 *
 * Clamped, because a session whose bounds are not yet known reports zero for both ends and an
 * unclamped marker would be positioned off the bar.
 */
export function alertPosition(alert: Alert, firstNanos: number, lastNanos: number): number {
  const span = lastNanos - firstNanos;
  if (span <= 0) {
    return 0;
  }
  return Math.min(1, Math.max(0, (alert.timestampStartNanos - firstNanos) / span));
}
