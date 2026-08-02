import { render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { CostPanel } from './CostPanel';
import { NarrativePanel } from './NarrativePanel';
import { useReplayStore } from '../store/replay-store';
import type { SessionCost } from '../lib/cost';
import type { Alert } from '../lib/alerts';

/**
 * What a reviewer sees about the AI layer: its cost, and whether it produced anything.
 *
 * Asserting on rendered text rather than component internals, per {@code AGENTS.md} §2. The
 * numbers themselves are the server's arithmetic and are tested there; what these check is that
 * the dashboard puts the counterfactual on screen beside what was actually spent, and that the
 * degraded path renders as a state rather than as a blank.
 */

const SESSION_COST: SessionCost = {
  symbol: 'AAPL',
  sessionDate: '2012-06-21',
  frontierProvider: 'anthropic',
  frontierModel: 'claude-opus-5',
  summary: {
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
      {
        provider: 'anthropic',
        modelId: 'claude-opus-5',
        tier: 'COMPLEX',
        narratives: 8,
        inputTokens: 9_600,
        outputTokens: 800,
        spentMicros: 113_700,
        meanCostMicros: 14_212,
      },
    ],
    latency: { samples: 62, p50Millis: 940, p90Millis: 1_800, p99Millis: 4_100, maxMillis: 4_100 },
  },
};

function alert(overrides: Partial<Alert>): Alert {
  return {
    id: 1,
    detector: 'spoofing',
    severity: 'CRITICAL',
    seqStart: 78_434,
    seqEnd: 78_442,
    timestampStartNanos: 34_300_000_000_000,
    timestampEndNanos: 34_300_185_000_000,
    summary: '1200 shares pulled after 185 ms',
    evidence: {},
    ...overrides,
  };
}

afterEach(() => {
  useReplayStore.getState().reset();
});

describe('CostPanel', () => {
  it('shows the saving beside both figures it was measured against', () => {
    useReplayStore.getState().setSessionCost(SESSION_COST);

    render(<CostPanel />);

    expect(screen.getByTestId('cost-saved').textContent).toContain('$0.32');
    expect(screen.getByTestId('cost-spent').textContent).toContain('$0.205500');
    expect(screen.getByTestId('cost-frontier').textContent).toContain('$0.527000');
    expect(screen.getByTestId('cost-cache-saved').textContent).toContain('$0.027000');
  });

  /** A saving without the model it was measured against is not a claim anyone can check. */
  it('names the model the counterfactual is priced against', () => {
    useReplayStore.getState().setSessionCost(SESSION_COST);

    render(<CostPanel />);

    expect(screen.getByText(/Every alert on claude-opus-5/).textContent).not.toBe('');
  });

  it('states that the counterfactual reuses the observed token counts', () => {
    useReplayStore.getState().setSessionCost(SESSION_COST);

    render(<CostPanel />);

    expect(screen.getByText(/models tokenise differently/).textContent).not.toBe('');
  });

  it('breaks the spend down by the model that did the work', () => {
    useReplayStore.getState().setSessionCost(SESSION_COST);

    render(<CostPanel />);

    const table = screen.getByTestId('cost-by-model');
    expect(table.textContent).toContain('anthropic/claude-haiku-4-5');
    expect(table.textContent).toContain('anthropic/claude-opus-5');
    expect(table.textContent).toContain('$0.001700');
    expect(table.textContent).toContain('$0.014212');
  });

  it('reports latency as percentiles rather than a mean', () => {
    useReplayStore.getState().setSessionCost(SESSION_COST);

    render(<CostPanel />);

    const latency = screen.getByTestId('cost-latency');
    expect(latency.textContent).toContain('940 ms');
    expect(latency.textContent).toContain('4100 ms');
    expect(latency.textContent).toContain('62 calls');
  });

  it('says a session was never narrated instead of reporting it as free', () => {
    useReplayStore.getState().setSessionCost({
      ...SESSION_COST,
      summary: { ...SESSION_COST.summary, narratives: 0 },
    });

    render(<CostPanel />);

    expect(screen.getByTestId('cost-empty').textContent).toContain(
      'No narratives for this session',
    );
    expect(screen.getByText(/do not depend on it/).textContent).not.toBe('');
  });
});

describe('NarrativePanel', () => {
  it('shows the explanation with the model that wrote it', () => {
    useReplayStore.getState().setAlerts([
      alert({
        narrative: {
          status: 'GENERATED',
          text: '1,200 shares were posted at 586.0000 and cancelled 185 ms later.',
          detail: '',
          provider: 'anthropic',
          model: 'claude-haiku-4-5',
          tier: 'SIMPLE',
          inputTokens: 1_200,
          outputTokens: 90,
          latencyMillis: 810,
          costMicros: 1_650,
          billed: true,
        },
      }),
    ]);
    useReplayStore.getState().selectAlert(1);

    render(<NarrativePanel />);

    expect(screen.getByTestId('narrative-text').textContent).toContain('cancelled 185 ms later');
    expect(screen.getByTestId('narrative-provenance').textContent).toContain(
      'SIMPLE · anthropic/claude-haiku-4-5',
    );
    expect(screen.getByTestId('narrative-provenance').textContent).toContain('810 ms · $0.001650');
  });

  /**
   * The degradation path, on screen.
   *
   * The alert, its severity and its evidence are all still there -- they were computed by a rule
   * before any model was involved. What is missing is a paragraph, and it says why.
   */
  it('renders an unavailable narrative as a state with a reason', () => {
    useReplayStore.getState().setAlerts([
      alert({
        narrative: {
          status: 'UNAVAILABLE',
          text: '',
          detail: "no client is configured for provider 'anthropic'",
          provider: '',
          model: '',
          tier: 'SIMPLE',
          inputTokens: 0,
          outputTokens: 0,
          latencyMillis: 0,
          costMicros: 0,
          billed: false,
        },
      }),
    ]);
    useReplayStore.getState().selectAlert(1);

    render(<NarrativePanel />);

    expect(screen.getByTestId('narrative-unavailable').textContent).toContain(
      "Narrative unavailable — no client is configured for provider 'anthropic'",
    );
    // The finding itself is unaffected.
    expect(screen.getByText('1200 shares pulled after 185 ms').textContent).not.toBe('');
  });

  it('distinguishes an alert nothing has looked at from one that failed', () => {
    useReplayStore.getState().setAlerts([alert({})]);
    useReplayStore.getState().selectAlert(1);

    render(<NarrativePanel />);

    expect(screen.getByTestId('narrative-none').textContent).toContain(
      'No narration run has looked at this alert',
    );
  });

  it('marks a reused narrative as what it avoided rather than what it charged', () => {
    useReplayStore.getState().setAlerts([
      alert({
        narrative: {
          status: 'CACHED',
          text: 'Reused text.',
          detail: '',
          provider: 'anthropic',
          model: 'claude-haiku-4-5',
          tier: 'SIMPLE',
          inputTokens: 1_200,
          outputTokens: 90,
          latencyMillis: 0,
          costMicros: 1_650,
          billed: false,
        },
      }),
    ]);
    useReplayStore.getState().selectAlert(1);

    render(<NarrativePanel />);

    expect(screen.getByTestId('narrative-provenance').textContent).toContain(
      'reused, would have cost $0.001650',
    );
  });

  it('prompts for a selection when none has been made', () => {
    render(<NarrativePanel />);

    expect(screen.getByText('Select an alert to see its explanation.').textContent).not.toBe('');
  });
});
