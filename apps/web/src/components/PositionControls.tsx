import { useCallback, useState } from 'react';
import { useReplayStore } from '../store/replay-store';
import { formatSessionTime } from '../lib/format';
import { alertPosition } from '../lib/alerts';

/**
 * The session clock and the scrubber.
 *
 * Split out of the transport bar for one reason: the position changes on every frame — up to
 * sixty times a second once the feed throttles it to the animation frame — and the speed
 * selector and play button have no business re-rendering that often. This component is the only
 * subscriber to `positionNanos`, so it is the only thing React re-renders at that rate.
 *
 * ## Scrubbing
 *
 * A drag produces a change event per pixel. Seeking on each one would fill the server's
 * sixty-four deep command queue in about a second and start earning 429s, so a drag only moves
 * local state; the seek is sent when the drag ends. While dragging, the clock shows where the
 * user is pointing rather than where the replay still is — otherwise the number under their
 * finger would be arguing with them.
 */

/** One millisecond, in nanoseconds. The finest a scrub can express, matching the clock's display. */
const SCRUB_STEP_NANOS = 1_000_000;

export interface PositionControlsProps {
  readonly onSeek: (timestampNanos: number) => void;
  readonly disabled: boolean;
}

export function PositionControls({ onSeek, disabled }: PositionControlsProps) {
  const positionNanos = useReplayStore((state) => state.positionNanos);
  const firstTimestampNanos = useReplayStore((state) => state.firstTimestampNanos);
  const lastTimestampNanos = useReplayStore((state) => state.lastTimestampNanos);
  const alerts = useReplayStore((state) => state.alerts);
  const selectedAlertId = useReplayStore((state) => state.selectedAlertId);

  const [scrubNanos, setScrubNanos] = useState<number | null>(null);

  const displayNanos = scrubNanos ?? positionNanos;
  // Before the first STATE frame the session bounds are both zero, which is not a usable range.
  const hasRange = lastTimestampNanos > firstTimestampNanos;

  const commit = useCallback(() => {
    if (scrubNanos !== null) {
      onSeek(scrubNanos);
      setScrubNanos(null);
    }
  }, [onSeek, scrubNanos]);

  return (
    <div className="position-controls">
      <output className="session-clock" aria-label="Session time">
        {formatSessionTime(displayNanos)}
      </output>
      <div className="scrubber-track">
        {/*
          Markers sit behind the slider rather than inside it: an <input type=range> has no
          addressable interior, and overlaying them keeps the native control's keyboard and
          pointer behaviour intact instead of reimplementing a slider to hold decorations.
        */}
        <div className="alert-markers" aria-hidden="true">
          {alerts.map((alert) => (
            <span
              key={alert.id}
              className={`alert-marker alert-marker-${alert.severity.toLowerCase()}${
                alert.id === selectedAlertId ? ' alert-marker-selected' : ''
              }`}
              style={{
                left: `${String(alertPosition(alert, firstTimestampNanos, lastTimestampNanos) * 100)}%`,
              }}
              title={`${alert.detector}: ${alert.summary}`}
            />
          ))}
        </div>
        <input
          type="range"
          className="scrubber"
          aria-label="Session position"
          min={firstTimestampNanos}
          max={hasRange ? lastTimestampNanos : firstTimestampNanos + SCRUB_STEP_NANOS}
          step={SCRUB_STEP_NANOS}
          value={displayNanos}
          disabled={disabled || !hasRange}
          onChange={(event) => {
            setScrubNanos(Number(event.target.value));
          }}
          onPointerUp={commit}
          onKeyUp={commit}
          onBlur={commit}
        />
      </div>
    </div>
  );
}
