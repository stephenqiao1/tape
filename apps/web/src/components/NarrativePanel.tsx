import { useReplayStore } from '../store/replay-store';
import { formatMicros } from '../lib/cost';
import type { Alert } from '../lib/alerts';

/**
 * The selected alert's explanation, with the provenance of the sentence attached.
 *
 * Deliberately below the evidence rather than above it. The detector's summary and the structured
 * payload are the finding; this is a rendering of them, and it is the least trustworthy thing on
 * the screen. Showing which model wrote it, what it cost and how long it took is what lets a
 * reviewer weigh it rather than believe it.
 *
 * The three states this renders are all real:
 *
 * - a narrative, generated or reused;
 * - `UNAVAILABLE` — a narration run looked at this alert and something went wrong, and it says
 *   what;
 * - no narration run has looked at this alert at all.
 *
 * None of them affects the alert itself, which is why this panel can be empty and the review can
 * still happen.
 */

function selectedAlert(alerts: readonly Alert[], selectedId: number | null): Alert | null {
  if (selectedId === null) {
    return null;
  }
  return alerts.find((alert) => alert.id === selectedId) ?? null;
}

export function NarrativePanel() {
  const alerts = useReplayStore((state) => state.alerts);
  const selectedAlertId = useReplayStore((state) => state.selectedAlertId);
  const alert = selectedAlert(alerts, selectedAlertId);

  if (alert === null) {
    return (
      <div className="narrative-panel" data-testid="narrative-panel">
        <p className="narrative-empty">Select an alert to see its explanation.</p>
      </div>
    );
  }

  const narrative = alert.narrative;

  return (
    <div className="narrative-panel" data-testid="narrative-panel">
      <p className="narrative-summary">{alert.summary}</p>

      {narrative === undefined ? (
        <p className="narrative-empty" data-testid="narrative-none">
          No narration run has looked at this alert.
        </p>
      ) : narrative.status === 'UNAVAILABLE' ? (
        <p className="narrative-unavailable" data-testid="narrative-unavailable">
          Narrative unavailable — {narrative.detail}
        </p>
      ) : (
        <>
          <p className="narrative-text" data-testid="narrative-text">
            {narrative.text}
          </p>
          <p className="narrative-provenance" data-testid="narrative-provenance">
            {narrative.tier} · {narrative.provider}/{narrative.model} ·{' '}
            {narrative.inputTokens.toLocaleString('en-US')} in /{' '}
            {narrative.outputTokens.toLocaleString('en-US')} out ·{' '}
            {narrative.status === 'CACHED'
              ? `reused, would have cost ${formatMicros(narrative.costMicros, 6)}`
              : `${String(narrative.latencyMillis)} ms · ${formatMicros(narrative.costMicros, 6)}`}
          </p>
        </>
      )}
    </div>
  );
}
