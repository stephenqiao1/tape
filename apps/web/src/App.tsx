import { useCallback, useMemo } from 'react';
import { BookGrid } from './components/BookGrid';
import { TapeGrid } from './components/TapeGrid';
import { TransportBar } from './components/TransportBar';
import { AlertGrid, SEEK_LEAD_NANOS } from './components/AlertGrid';
import { NarrativePanel } from './components/NarrativePanel';
import { CostPanel } from './components/CostPanel';
import { MarketFeed } from './store/market-feed';
import { storeTransportSink } from './store/replay-store';
import { readConfig } from './lib/config';
import { useReplayStore } from './store/replay-store';
import type { Alert } from './lib/alerts';
import { useReplayConnection } from './hooks/useReplayConnection';
import './app.css';

/**
 * The viewer shell: a transport bar, a level 2 ladder and a tape.
 *
 * The composition root, and the only place the pieces know about each other. The feed is created
 * once and outlives every render — it holds the book and the tape, so recreating it would drop
 * the market data on the floor whenever React felt like re-running the component.
 */

export interface AppProps {
  /**
   * Whether to open a socket. False in tests, which render the shell without a server.
   *
   * An escape hatch rather than a feature: without it the component under test would open a
   * WebSocket to nowhere and start an exponential-backoff reconnect loop inside the runner.
   */
  readonly autoConnect?: boolean;
}

export function App({ autoConnect = true }: AppProps) {
  const config = useMemo(
    () => readConfig(typeof window === 'undefined' ? '' : window.location.search),
    [],
  );
  const feed = useMemo(() => new MarketFeed({ transport: storeTransportSink }), []);
  const sendCommand = useReplayConnection({ feed, config, enabled: autoConnect });

  /**
   * Land just before the pattern and stop.
   *
   * Half a second of lead so the opening messages are ahead of the playhead rather than already
   * behind it -- seeking exactly to the first message would put a reviewer at the instant it
   * started, with nothing yet on screen to compare against. The pause is what makes it reviewable
   * at all: at any speed above 1x the pattern would be over before it could be watched.
   */
  const onSelectAlert = useCallback(
    (alert: Alert) => {
      useReplayStore.getState().selectAlert(alert.id);
      sendCommand({
        command: 'seek',
        timestampNanos: Math.max(0, alert.timestampStartNanos - SEEK_LEAD_NANOS),
      });
      sendCommand({ command: 'pause' });
    },
    [sendCommand],
  );

  return (
    <main className="app">
      <TransportBar onCommand={sendCommand} />
      <section className="panels">
        <section className="panel" aria-label="Order book">
          <h2>Book</h2>
          <BookGrid feed={feed} />
        </section>
        <section className="panel" aria-label="Time and sales">
          <h2>Time &amp; sales</h2>
          <TapeGrid feed={feed} />
        </section>
        <section className="panel alerts-panel" aria-label="Surveillance alerts">
          <h2>Alerts</h2>
          <AlertGrid onSelect={onSelectAlert} />
          <NarrativePanel />
        </section>
        {/*
          The cost of the AI layer, in the same view as the thing it annotates. Kept beside the
          alerts on purpose: a spend figure on its own dashboard is a number nobody looks at, and
          the question it answers -- "is this worth what it costs" -- is only askable next to the
          output.
        */}
        <section className="panel cost-section" aria-label="Narrative cost">
          <h2>AI cost</h2>
          <CostPanel />
        </section>
      </section>
    </main>
  );
}
