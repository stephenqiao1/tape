import { useCallback } from 'react';
import { useReplayStore } from '../store/replay-store';
import { PositionControls } from './PositionControls';
import { formatShares, formatSpeed } from '../lib/format';
import type { ReplayCommand } from '../lib/replay-commands';

/**
 * Play, pause, scrub, speed, clock and throughput.
 *
 * Commands go out through the `onCommand` prop rather than being sent from here, so this stays a
 * function of store state and a callback — which is what lets a test drive it with real clicks
 * and assert on what the user sees, without a socket or a server.
 *
 * Nothing here sets playback state optimistically. The server queues a command and applies it on
 * the replay's own tick thread, so the button reflects the last STATE frame, not the last click.
 * A button that flipped to "Pause" before the replay actually paused would be lying about
 * roughly one tick in twenty — and lying most visibly when the replay is struggling, which is
 * exactly when a user needs to trust it.
 */

const SPEED_OPTIONS = [0.1, 0.25, 0.5, 1, 2, 5, 10, 25, 50, 100, 250, 500, 1000] as const;

export interface TransportBarProps {
  readonly onCommand: (command: ReplayCommand) => void;
}

export function TransportBar({ onCommand }: TransportBarProps) {
  const playback = useReplayStore((state) => state.playback);
  const speed = useReplayStore((state) => state.speed);
  const messagesPerSecond = useReplayStore((state) => state.messagesPerSecond);
  const droppedFrames = useReplayStore((state) => state.droppedFrames);
  const lagging = useReplayStore((state) => state.lagging);
  const symbol = useReplayStore((state) => state.session?.symbol ?? null);
  const sessionDate = useReplayStore((state) => state.session?.sessionDate ?? null);
  const connectionStatus = useReplayStore((state) => state.connection.status);
  const stale = useReplayStore((state) => state.connection.stale);

  // Until the first STATE frame there is no session id, and nothing can be commanded.
  const ready = useReplayStore((state) => state.session !== null);
  const playing = playback === 'PLAYING';

  const onSeek = useCallback(
    (timestampNanos: number) => {
      onCommand({ command: 'seek', timestampNanos });
    },
    [onCommand],
  );

  return (
    <header className="transport-bar">
      <div className="transport-group">
        <button
          type="button"
          className="transport-button"
          disabled={!ready}
          onClick={() => {
            onCommand(playing ? { command: 'pause' } : { command: 'play' });
          }}
        >
          {playing ? 'Pause' : 'Play'}
        </button>

        <label className="speed-select">
          <span>Speed</span>
          <select
            value={speed}
            disabled={!ready}
            onChange={(event) => {
              onCommand({ command: 'setSpeed', speed: Number(event.target.value) });
            }}
          >
            {SPEED_OPTIONS.map((option) => (
              <option key={option} value={option}>
                {formatSpeed(option)}
              </option>
            ))}
          </select>
        </label>
      </div>

      <PositionControls onSeek={onSeek} disabled={!ready} />

      <dl className="transport-readouts">
        <div>
          <dt>Session</dt>
          <dd>{symbol === null || sessionDate === null ? '—' : `${symbol} ${sessionDate}`}</dd>
        </div>
        <div>
          <dt>State</dt>
          <dd>{playback}</dd>
        </div>
        <div>
          <dt>Msg/s</dt>
          {/* Wall-clock throughput, not session-time. The number that says whether it keeps up. */}
          <dd>{formatShares(messagesPerSecond)}</dd>
        </div>
        <div>
          <dt>Connection</dt>
          <dd>{connectionStatus}</dd>
        </div>
      </dl>

      {lagging ? <p className="transport-warning">Replay is behind its target rate</p> : null}
      {stale ? <p className="transport-warning">Frames dropped — waiting for a snapshot</p> : null}
      {droppedFrames > 0 ? (
        <p className="transport-note">
          {formatShares(droppedFrames)} frames dropped this connection
        </p>
      ) : null}
    </header>
  );
}
