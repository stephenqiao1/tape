import { useCallback, useEffect } from 'react';
import { ReplayClient } from '../lib/replay-client';
import { sendCommand, type ReplayCommand } from '../lib/replay-commands';
import { ReplayResumer } from '../lib/replay-resume';
import { fetchAlerts } from '../lib/alerts';
import { fetchSessionCost } from '../lib/cost';
import { replayWebSocketUrl, type AppConfig } from '../lib/config';
import { useReplayStore } from '../store/replay-store';
import type { MarketFeed } from '../store/market-feed';

/**
 * Owns the socket for the lifetime of the app: opens it, points its frames at the feed, starts
 * the animation-frame pump that drains the feed into the grids, and puts the viewer back where it
 * was after a reconnect.
 *
 * Returns a command sender that reads the session id at call time rather than closing over it.
 * The id only exists after the first STATE frame, and it changes on every reconnect — one
 * connection is one replay, so a dropped socket means a *new* replay with a new id. Capturing it
 * in a dependency array would send commands to a replay that no longer exists.
 */

export interface UseReplayConnectionOptions {
  readonly feed: MarketFeed;
  readonly config: AppConfig;
  /** False in tests, and anywhere a live socket is not wanted. */
  readonly enabled: boolean;
}

export function useReplayConnection({
  feed,
  config,
  enabled,
}: UseReplayConnectionOptions): (command: ReplayCommand) => void {
  const send = useCallback(
    (sessionId: string, command: ReplayCommand) =>
      sendCommand({ baseUrl: config.apiBaseUrl }, sessionId, command).then((outcome) => {
        if (outcome.kind !== 'accepted') {
          console.warn('replay command rejected:', command.command, outcome);
        }
        return outcome;
      }),
    [config.apiBaseUrl],
  );

  useEffect(() => {
    if (!enabled) {
      return;
    }
    const resumer = new ReplayResumer();
    const client = new ReplayClient({
      url: replayWebSocketUrl(config),
      handlers: {
        onFrame: (frame) => {
          feed.onFrame(frame);
          if (frame.type === 'STATE') {
            restore(frame.sessionId, resumer.onStateFrame(frame));
            loadAlertsOnce(frame.symbol, frame.sessionDate);
          }
        },
        onConnectionState: (state) => {
          if (state.status === 'reconnecting') {
            // Flush first: the feed throttles the position to the animation frame, and at 1000x
            // one unflushed frame is sixteen seconds of session time to come back short by.
            feed.flush();
            const current = useReplayStore.getState();
            resumer.captureOnDisconnect({
              positionNanos: current.positionNanos,
              speed: current.speed,
              playing: current.playback === 'PLAYING',
            });
          }
          useReplayStore.getState().setConnection(state);
        },
        onProtocolViolation: (reason) => {
          // Surfaced, never swallowed: a malformed frame means the ladder on screen may be
          // wrong, and a viewer that silently drew a wrong book would be worse than one that
          // showed nothing.
          console.warn('replay protocol violation:', reason);
          useReplayStore.getState().noteProtocolViolation(reason);
        },
      },
    });

    /**
     * Fetches the session's alerts the first time a STATE frame names the session.
     *
     * Once, not per frame: the batch scan's output does not change while a replay is running, and
     * the markers are a picture of the whole day rather than of where the replay has reached.
     */
    let alertsRequestedFor: string | null = null;
    function loadAlertsOnce(symbol: string, sessionDate: string): void {
      const key = `${symbol}/${sessionDate}`;
      if (alertsRequestedFor === key) {
        return;
      }
      alertsRequestedFor = key;
      void fetchAlerts({ baseUrl: config.apiBaseUrl, symbol, sessionDate }).then(
        (alerts) => {
          useReplayStore.getState().setAlerts(alerts);
        },
        (error: unknown) => {
          // A session that was never scanned has no alerts, and that is a normal state -- the
          // viewer still shows a book. Worth saying once, not worth failing over.
          console.warn('could not load surveillance alerts:', error);
        },
      );
      // Separately, and separately allowed to fail. The cost dashboard is an accounting view of
      // an optional layer; if it does not load, the alerts and the book are unaffected.
      void fetchSessionCost({ baseUrl: config.apiBaseUrl, symbol, sessionDate }).then(
        (cost) => {
          useReplayStore.getState().setSessionCost(cost);
        },
        (error: unknown) => {
          console.warn('could not load narrative cost summary:', error);
        },
      );
    }

    /**
     * Issues the restoring commands one at a time.
     *
     * Sequentially, not in parallel: three concurrent POSTs can reach the server in any order,
     * and a seek applied after the play it was meant to precede would leave the replay running
     * from the wrong place.
     */
    function restore(sessionId: string, commands: readonly ReplayCommand[]): void {
      if (commands.length === 0) {
        return;
      }
      void (async () => {
        for (const command of commands) {
          const outcome = await send(sessionId, command);
          if (outcome.kind !== 'accepted') {
            // The replay went away again mid-restore. The next reconnect will try afresh; the
            // alternative is issuing the rest of a sequence at a session that cannot apply it.
            return;
          }
        }
      })();
    }

    useReplayStore.getState().reset();
    feed.reset();
    feed.start();
    client.connect();

    return () => {
      feed.stop();
      client.close();
      feed.reset();
      resumer.reset();
      useReplayStore.getState().reset();
    };
  }, [feed, config, enabled, send]);

  return useCallback(
    (command: ReplayCommand) => {
      const session = useReplayStore.getState().session;
      if (session === null) {
        // Every control is disabled until the first STATE frame arrives, so this is a race
        // rather than a normal path — but a command with no id would 404 confusingly.
        return;
      }
      void send(session.sessionId, command).catch((error: unknown) => {
        console.error('replay command failed:', error);
      });
    },
    [send],
  );
}
