import { useReplayStore } from '../store/replay-store';
import { formatMicros, formatTokens, savedFraction } from '../lib/cost';

/**
 * What the AI layer cost this session, and what it would have cost without the router.
 *
 * The headline is the counterfactual. Everything else on this panel is context for it: the
 * per-model split shows *where* the saving came from, the latency distribution shows what the
 * cheap tier costs in responsiveness, and the counts show how much of the work the cache did
 * rather than the router.
 *
 * Plain markup rather than a grid. This is a handful of numbers read once, not a scrolling data
 * set, and AG Grid here would be a dependency doing a `<dl>`'s job.
 */

/** A session nobody has narrated. Shown rather than hidden: zero spend is a real answer. */
function EmptyState({ reason }: { readonly reason: string }) {
  return (
    <div className="cost-empty" data-testid="cost-empty">
      <p>No narratives for this session.</p>
      <p className="cost-note">{reason}</p>
    </div>
  );
}

export function CostPanel() {
  const cost = useReplayStore((state) => state.sessionCost);

  if (cost === null) {
    return <EmptyState reason="The cost summary has not loaded yet." />;
  }
  const summary = cost.summary;
  if (summary.narratives === 0) {
    return (
      <EmptyState reason="Run the narrate profile over this session to generate explanations. Alerts and their evidence do not depend on it." />
    );
  }

  const savedPercent = Math.round(savedFraction(summary) * 100);

  return (
    <div className="cost-panel" data-testid="cost-panel">
      {/*
        The number the router is arguing for. Both sides of the comparison are shown, because a
        saving without the figure it was measured against is a marketing number.
      */}
      <div className="cost-headline">
        <div className="cost-headline-figure">
          <span className="cost-value" data-testid="cost-saved">
            {formatMicros(summary.routerSavedMicros)}
          </span>
          <span className="cost-label">saved by routing ({savedPercent}%)</span>
        </div>
        <dl className="cost-comparison">
          <div>
            <dt>Actually spent</dt>
            <dd data-testid="cost-spent">{formatMicros(summary.spentMicros, 6)}</dd>
          </div>
          <div>
            <dt>Every alert on {cost.frontierModel}</dt>
            <dd data-testid="cost-frontier">{formatMicros(summary.frontierOnlyMicros, 6)}</dd>
          </div>
          <div>
            <dt>Avoided by the cache</dt>
            <dd data-testid="cost-cache-saved">{formatMicros(summary.cacheSavedMicros, 6)}</dd>
          </div>
        </dl>
      </div>

      <p className="cost-note">
        The counterfactual re-prices the calls that were actually made at {cost.frontierProvider}
        &nbsp;{cost.frontierModel} rates. It reuses the observed token counts, which is an estimate:
        models tokenise differently, so the frontier model would not have seen exactly these counts.
        The prompts are identical in bytes and the difference is small next to the price ratio.
      </p>

      <dl className="cost-counts">
        <div>
          <dt>Alerts</dt>
          <dd>{summary.narratives}</dd>
        </div>
        <div>
          <dt>Generated</dt>
          <dd>{summary.generated}</dd>
        </div>
        <div>
          <dt>From cache</dt>
          <dd>{summary.cached}</dd>
        </div>
        <div>
          <dt>Unavailable</dt>
          <dd>{summary.unavailable}</dd>
        </div>
        <div>
          <dt>Tokens in / out</dt>
          <dd>
            {formatTokens(summary.inputTokens)} / {formatTokens(summary.outputTokens)}
          </dd>
        </div>
      </dl>

      {/*
        Omitted rather than shown empty. A header row over no rows reads as "the breakdown is
        missing"; the counts above already say that nothing was generated.
      */}
      {summary.byModel.length === 0 ? null : (
        <table className="cost-table" data-testid="cost-by-model">
          <caption>Cost per alert by model</caption>
          <thead>
            <tr>
              <th scope="col">Tier</th>
              <th scope="col">Model</th>
              <th scope="col">Alerts</th>
              <th scope="col">Tokens in / out</th>
              <th scope="col">Spent</th>
              <th scope="col">Each</th>
            </tr>
          </thead>
          <tbody>
            {summary.byModel.map((model) => (
              <tr key={`${model.provider}/${model.modelId}`}>
                <td>{model.tier}</td>
                <td>
                  {model.provider}/{model.modelId}
                </td>
                <td className="cost-number">{model.narratives}</td>
                <td className="cost-number">
                  {formatTokens(model.inputTokens)} / {formatTokens(model.outputTokens)}
                </td>
                <td className="cost-number">{formatMicros(model.spentMicros, 6)}</td>
                <td className="cost-number">{formatMicros(model.meanCostMicros, 6)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {/*
        Percentiles rather than a mean. A mean latency over a mixed-tier run is the average of two
        different populations and describes neither.
      */}
      <dl className="cost-counts" data-testid="cost-latency">
        <div>
          <dt>Latency p50</dt>
          <dd>{summary.latency.p50Millis} ms</dd>
        </div>
        <div>
          <dt>p90</dt>
          <dd>{summary.latency.p90Millis} ms</dd>
        </div>
        <div>
          <dt>p99</dt>
          <dd>{summary.latency.p99Millis} ms</dd>
        </div>
        <div>
          <dt>max</dt>
          <dd>{summary.latency.maxMillis} ms</dd>
        </div>
        <div>
          <dt>over</dt>
          <dd>{summary.latency.samples} calls</dd>
        </div>
      </dl>
    </div>
  );
}
