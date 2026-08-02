import { describe, expect, it } from 'vitest';
import { EMPTY_SUMMARY, fetchSessionCost, formatMicros, savedFraction } from './cost';
import type { CostSummary } from './cost';

/**
 * Reading and formatting the cost numbers.
 *
 * The arithmetic itself is the server's — and is tested there against worked-out values — so what
 * matters here is that the client neither corrupts the integers on the way in nor invents
 * precision on the way out.
 */

function jsonResponse(body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status: 200,
    headers: { 'content-type': 'application/json' },
  });
}

const SUMMARY = {
  narratives: 80,
  generated: 62,
  cached: 18,
  unavailable: 0,
  inputTokens: 74_400,
  outputTokens: 6_200,
  spentMicros: 205_500,
  frontierOnlyMicros: 527_000,
  routerSavedMicros: 321_500,
  cacheSavedMicros: 27_000,
  byModel: [
    {
      provider: 'anthropic',
      modelId: 'claude-haiku-4-5',
      tier: 'SIMPLE',
      narratives: 54,
      inputTokens: 64_800,
      outputTokens: 5_400,
      spentMicros: 91_800,
      meanCostMicros: 1_700,
    },
  ],
  latency: { samples: 62, p50Millis: 940, p90Millis: 1_800, p99Millis: 4_100, maxMillis: 4_100 },
};

describe('formatMicros', () => {
  it('formats integer micros as a currency amount without dividing by a million', () => {
    expect(formatMicros(1_500_000)).toBe('$1.50');
    expect(formatMicros(205_500)).toBe('$0.20');
    expect(formatMicros(205_500, 6)).toBe('$0.205500');
  });

  it('keeps sub-cent amounts visible at full precision', () => {
    // A single cheap narrative costs about 1,500 micros. Rounded to cents it is $0.00, which is
    // why the per-alert figures on the dashboard are shown at six places rather than two.
    expect(formatMicros(1_500)).toBe('$0.00');
    expect(formatMicros(1_500, 6)).toBe('$0.001500');
  });

  it('groups thousands and keeps a sign', () => {
    expect(formatMicros(12_345_678_900)).toBe('$12,345.67');
    expect(formatMicros(-500_000)).toBe('-$0.50');
  });

  it('shows whole units when asked for no decimals', () => {
    expect(formatMicros(1_500_000, 0)).toBe('$1');
  });
});

describe('savedFraction', () => {
  it('reports what share of the counterfactual the router avoided', () => {
    expect(savedFraction(SUMMARY as CostSummary)).toBeCloseTo(321_500 / 527_000, 10);
  });

  it('reports zero rather than NaN for a session that was never narrated', () => {
    expect(savedFraction(EMPTY_SUMMARY)).toBe(0);
  });
});

describe('fetchSessionCost', () => {
  it('reads the summary and the model the counterfactual is priced against', async () => {
    const cost = await fetchSessionCost({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl: () =>
        Promise.resolve(
          jsonResponse({
            symbol: 'AAPL',
            sessionDate: '2012-06-21',
            frontierProvider: 'anthropic',
            frontierModel: 'claude-opus-5',
            summary: SUMMARY,
          }),
        ),
    });

    expect(cost.frontierModel).toBe('claude-opus-5');
    expect(cost.summary.spentMicros).toBe(205_500);
    expect(cost.summary.routerSavedMicros).toBe(321_500);
    expect(cost.summary.byModel).toHaveLength(1);
    expect(cost.summary.byModel[0]?.modelId).toBe('claude-haiku-4-5');
    expect(cost.summary.latency.p99Millis).toBe(4_100);
  });

  it('requests the session it was asked for, url-encoded', async () => {
    let requested = '';
    await fetchSessionCost({
      baseUrl: 'http://engine',
      symbol: 'BRK B',
      sessionDate: '2012-06-21',
      fetchImpl: (input) => {
        requested = input;
        return Promise.resolve(jsonResponse({ summary: SUMMARY }));
      },
    });

    expect(requested).toBe('http://engine/api/narratives/BRK%20B/2012-06-21/cost');
  });

  /** A session nobody has narrated is a normal state, not an error — it just cost nothing. */
  it('reads a session with no narratives as zero rather than failing', async () => {
    const cost = await fetchSessionCost({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl: () =>
        Promise.resolve(
          jsonResponse({
            symbol: 'AAPL',
            sessionDate: '2012-06-21',
            frontierProvider: 'anthropic',
            frontierModel: 'claude-opus-5',
            summary: {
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
              latency: { samples: 0, p50Millis: 0, p90Millis: 0, p99Millis: 0, maxMillis: 0 },
            },
          }),
        ),
    });

    expect(cost.summary.narratives).toBe(0);
    expect(cost.summary.byModel).toEqual([]);
  });

  it('surfaces a failed request rather than reporting a free session', async () => {
    await expect(
      fetchSessionCost({
        baseUrl: 'http://engine',
        symbol: 'AAPL',
        sessionDate: '2012-06-21',
        fetchImpl: () => Promise.resolve(new Response('nope', { status: 503 })),
      }),
    ).rejects.toThrow('HTTP 503');
  });
});
