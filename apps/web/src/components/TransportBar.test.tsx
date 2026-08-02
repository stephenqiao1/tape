import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { TransportBar } from './TransportBar';
import { useReplayStore } from '../store/replay-store';
import type { StateFrame } from '../lib/protocol';

/**
 * The transport bar, driven the way a user drives it.
 *
 * Assertions are on roles and visible text rather than on component internals, per `AGENTS.md`
 * §2. The store is real — it is as much the thing under test as the markup is — and only the
 * command sink is a double, because "the click reached the server" is the one fact this
 * component is responsible for.
 *
 * No `jest-dom`: the four matchers it would buy here are one property read each, and the
 * repository's position on dependencies is that a library replacing obvious code is not worth
 * the supply chain.
 */

function stateFrame(overrides: Partial<StateFrame> = {}): StateFrame {
  return {
    type: 'STATE',
    frameSeq: 1,
    sessionTimestampNanos: 34_200_000_000_000,
    sessionId: 'session-1',
    symbol: 'AAPL',
    sessionDate: '2012-06-21',
    state: 'PAUSED',
    speed: 1,
    positionNanos: 34_200_000_000_000,
    firstTimestampNanos: 34_200_000_000_000,
    lastTimestampNanos: 57_600_000_000_000,
    seq: 1,
    messagesReplayed: 0,
    messagesPerSecond: 0,
    droppedFrames: 0,
    lagging: false,
    tickIntervalNanos: 50_000_000,
    depth: 10,
    ...overrides,
  };
}

function connect(overrides: Partial<StateFrame> = {}): void {
  useReplayStore.getState().applyStateFrame(stateFrame(overrides));
}

function clockText() {
  return screen.getByLabelText('Session time').textContent;
}

describe('TransportBar', () => {
  beforeEach(() => {
    useReplayStore.getState().reset();
  });

  it('disables every control until the first state frame arrives', () => {
    // The session id rides in that frame, and without it there is nothing to command.
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Play' }).disabled).toBe(true);
    expect(screen.getByRole<HTMLSelectElement>('combobox', { name: /speed/i }).disabled).toBe(true);
    expect(
      screen.getByRole<HTMLInputElement>('slider', { name: 'Session position' }).disabled,
    ).toBe(true);
  });

  it('enables the controls once a session is known', () => {
    connect();
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Play' }).disabled).toBe(false);
  });

  it('sends play when paused and pause when playing', () => {
    const onCommand = vi.fn();
    connect({ state: 'PAUSED' });
    const { rerender } = render(<TransportBar onCommand={onCommand} />);

    fireEvent.click(screen.getByRole('button', { name: 'Play' }));
    expect(onCommand).toHaveBeenCalledWith({ command: 'play' });

    connect({ state: 'PLAYING' });
    rerender(<TransportBar onCommand={onCommand} />);

    fireEvent.click(screen.getByRole('button', { name: 'Pause' }));
    expect(onCommand).toHaveBeenCalledWith({ command: 'pause' });
  });

  it('shows the state the server reports rather than the button that was clicked', () => {
    // The server queues a command and applies it on the replay's own tick thread. A button that
    // flipped optimistically would be wrong for about a tick, and most visibly wrong when the
    // replay is struggling — exactly when it needs to be trusted.
    const onCommand = vi.fn();
    connect({ state: 'PAUSED' });
    render(<TransportBar onCommand={onCommand} />);

    fireEvent.click(screen.getByRole('button', { name: 'Play' }));

    expect(screen.getByRole('button', { name: 'Play' }).textContent).toBe('Play');
  });

  it('sends a speed change', () => {
    const onCommand = vi.fn();
    connect();
    render(<TransportBar onCommand={onCommand} />);

    fireEvent.change(screen.getByRole('combobox', { name: /speed/i }), {
      target: { value: '1000' },
    });

    expect(onCommand).toHaveBeenCalledWith({ command: 'setSpeed', speed: 1000 });
  });

  it('offers the speeds the server accepts, from 0.1x to 1000x', () => {
    connect();
    render(<TransportBar onCommand={vi.fn()} />);

    const options = screen
      .getAllByRole<HTMLOptionElement>('option')
      .map((option) => option.textContent);

    expect(options[0]).toBe('0.1x');
    expect(options.at(-1)).toBe('1000x');
  });

  it('shows the session clock to the millisecond', () => {
    connect({ positionNanos: 34_200_000_000_000 });
    render(<TransportBar onCommand={vi.fn()} />);

    expect(clockText()).toBe('09:30:00.000');
  });

  it('runs the clock as the position advances between state frames', () => {
    connect();
    const { rerender } = render(<TransportBar onCommand={vi.fn()} />);

    useReplayStore.getState().setPosition(45_296_123_456_789);
    rerender(<TransportBar onCommand={vi.fn()} />);

    expect(clockText()).toBe('12:34:56.123');
  });

  it('shows the wall-clock message rate', () => {
    connect({ messagesPerSecond: 412_000 });
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByText('412,000').textContent).toBe('412,000');
  });

  it('seeks when a scrub ends, not while it is moving', () => {
    // A drag emits a change event per pixel. Seeking on each would fill the server's 64-deep
    // command queue in about a second and start earning 429s.
    const onCommand = vi.fn();
    connect();
    render(<TransportBar onCommand={onCommand} />);
    const slider = screen.getByRole('slider', { name: 'Session position' });

    fireEvent.change(slider, { target: { value: '40000000000000' } });
    fireEvent.change(slider, { target: { value: '45000000000000' } });
    expect(onCommand).not.toHaveBeenCalled();

    fireEvent.pointerUp(slider);

    expect(onCommand).toHaveBeenCalledTimes(1);
    expect(onCommand).toHaveBeenCalledWith({ command: 'seek', timestampNanos: 45_000_000_000_000 });
  });

  it('shows the scrub target while dragging rather than where the replay still is', () => {
    connect({ positionNanos: 34_200_000_000_000 });
    render(<TransportBar onCommand={vi.fn()} />);

    fireEvent.change(screen.getByRole('slider', { name: 'Session position' }), {
      target: { value: '45296123000000' },
    });

    expect(clockText()).toBe('12:34:56.123');
  });

  it('spans the whole session on the scrubber', () => {
    connect();
    render(<TransportBar onCommand={vi.fn()} />);
    const slider = screen.getByRole<HTMLInputElement>('slider', { name: 'Session position' });

    expect(slider.min).toBe('34200000000000');
    expect(slider.max).toBe('57600000000000');
  });

  it('warns when the replay is behind its target rate', () => {
    connect({ lagging: true });
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByText('Replay is behind its target rate').tagName).toBe('P');
  });

  it('warns that the book is stale while waiting for a resynchronising snapshot', () => {
    connect();
    useReplayStore.getState().setConnection({
      status: 'open',
      attempt: 0,
      retryDelayMillis: null,
      closeCode: null,
      closeReason: null,
      stale: true,
      missedFrames: 7,
    });
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByText('Frames dropped — waiting for a snapshot').tagName).toBe('P');
  });

  it('reports the symbol and date being replayed', () => {
    connect();
    render(<TransportBar onCommand={vi.fn()} />);

    expect(screen.getByText('AAPL 2012-06-21').tagName).toBe('DD');
  });
});
