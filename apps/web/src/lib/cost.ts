/**
 * What a session's narratives cost, as `GET /api/narratives/{symbol}/{date}/cost` serves it.
 *
 * The server does the arithmetic. This file's job is to read the numbers without corrupting them
 * and to format them for a human — which for money means formatting integer micros as a decimal
 * string rather than dividing by a million and hoping.
 */

export interface ModelBreakdown {
  readonly provider: string;
  readonly modelId: string;
  /** `SIMPLE` or `COMPLEX`. */
  readonly tier: string;
  readonly narratives: number;
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly spentMicros: number;
  readonly meanCostMicros: number;
}

export interface LatencyDistribution {
  readonly samples: number;
  readonly p50Millis: number;
  readonly p90Millis: number;
  readonly p99Millis: number;
  readonly maxMillis: number;
}

export interface CostSummary {
  readonly narratives: number;
  readonly generated: number;
  readonly cached: number;
  readonly unavailable: number;
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly spentMicros: number;
  /** The counterfactual: the same calls, priced at the frontier model's rates. */
  readonly frontierOnlyMicros: number;
  readonly routerSavedMicros: number;
  readonly cacheSavedMicros: number;
  readonly byModel: readonly ModelBreakdown[];
  readonly latency: LatencyDistribution;
}

export interface SessionCost {
  readonly symbol: string;
  readonly sessionDate: string;
  readonly frontierProvider: string;
  /** Named on the dashboard, because "would have cost X" without a model is not a claim. */
  readonly frontierModel: string;
  readonly summary: CostSummary;
}

const EMPTY_LATENCY: LatencyDistribution = {
  samples: 0,
  p50Millis: 0,
  p90Millis: 0,
  p99Millis: 0,
  maxMillis: 0,
};

export const EMPTY_SUMMARY: CostSummary = {
  narratives: 0,
  generated: 0,
  cached: 0,
  unavailable: 0,
  inputTokens: 0,
  outputTokens: 0,
  spentMicros: 0,
  frontierOnlyMicros: 0,
  routerSavedMicros: 0,
  cacheSavedMicros: 0,
  byModel: [],
  latency: EMPTY_LATENCY,
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function num(value: unknown): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : 0;
}

function str(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

function readBreakdown(value: unknown): ModelBreakdown | null {
  if (!isRecord(value)) {
    return null;
  }
  return {
    provider: str(value['provider']),
    modelId: str(value['modelId']),
    tier: str(value['tier']),
    narratives: num(value['narratives']),
    inputTokens: num(value['inputTokens']),
    outputTokens: num(value['outputTokens']),
    spentMicros: num(value['spentMicros']),
    meanCostMicros: num(value['meanCostMicros']),
  };
}

function readSummary(value: unknown): CostSummary {
  if (!isRecord(value)) {
    return EMPTY_SUMMARY;
  }
  const rawModels = Array.isArray(value['byModel']) ? value['byModel'] : [];
  const byModel: ModelBreakdown[] = [];
  for (const entry of rawModels) {
    const model = readBreakdown(entry);
    if (model !== null) {
      byModel.push(model);
    }
  }
  const latency = isRecord(value['latency']) ? value['latency'] : {};
  return {
    narratives: num(value['narratives']),
    generated: num(value['generated']),
    cached: num(value['cached']),
    unavailable: num(value['unavailable']),
    inputTokens: num(value['inputTokens']),
    outputTokens: num(value['outputTokens']),
    spentMicros: num(value['spentMicros']),
    frontierOnlyMicros: num(value['frontierOnlyMicros']),
    routerSavedMicros: num(value['routerSavedMicros']),
    cacheSavedMicros: num(value['cacheSavedMicros']),
    byModel,
    latency: {
      samples: num(latency['samples']),
      p50Millis: num(latency['p50Millis']),
      p90Millis: num(latency['p90Millis']),
      p99Millis: num(latency['p99Millis']),
      maxMillis: num(latency['maxMillis']),
    },
  };
}

export type FetchLike = (input: string) => Promise<Response>;

export interface CostQuery {
  readonly baseUrl: string;
  readonly symbol: string;
  /** ISO `yyyy-mm-dd`. */
  readonly sessionDate: string;
  readonly fetchImpl?: FetchLike;
}

/** The session's spend. Throws only on a transport or protocol failure, never on "never narrated". */
export async function fetchSessionCost(query: CostQuery): Promise<SessionCost> {
  const get = query.fetchImpl ?? ((input: string) => fetch(input));
  const url = `${query.baseUrl}/api/narratives/${encodeURIComponent(query.symbol)}/${encodeURIComponent(query.sessionDate)}/cost`;

  const response = await get(url);
  if (!response.ok) {
    throw new Error(`cost request failed: HTTP ${String(response.status)}`);
  }
  const body: unknown = await response.json();
  if (!isRecord(body)) {
    throw new Error('cost response was not an object');
  }
  return {
    symbol: str(body['symbol']),
    sessionDate: str(body['sessionDate']),
    frontierProvider: str(body['frontierProvider']),
    frontierModel: str(body['frontierModel']),
    summary: readSummary(body['summary']),
  };
}

/**
 * Integer micros as a currency string.
 *
 * The division is on the *formatted digits*, not on the value: `micros / 1e6` would put a float in
 * the middle of a money path, and the whole server side goes to some trouble to keep one out.
 *
 * @param fractionDigits how many decimal places to show. Six is the full precision micros carry;
 *   two is what a total is read at.
 */
export function formatMicros(micros: number, fractionDigits = 2): string {
  const negative = micros < 0;
  const magnitude = Math.abs(Math.round(micros));
  const whole = Math.floor(magnitude / 1_000_000);
  const fraction = String(magnitude % 1_000_000).padStart(6, '0');
  const shown = fractionDigits <= 0 ? '' : `.${fraction.slice(0, fractionDigits)}`;
  return `${negative ? '-' : ''}$${whole.toLocaleString('en-US')}${shown}`;
}

/**
 * How much of the counterfactual the router avoided, as a percentage.
 *
 * Zero when nothing was spent either way, rather than NaN: a session with no narratives has not
 * saved 0% or 100%, and a dashboard showing `NaN%` is a dashboard nobody trusts again.
 */
export function savedFraction(summary: CostSummary): number {
  if (summary.frontierOnlyMicros <= 0) {
    return 0;
  }
  return summary.routerSavedMicros / summary.frontierOnlyMicros;
}

export function formatTokens(tokens: number): string {
  return tokens.toLocaleString('en-US');
}
