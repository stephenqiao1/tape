import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { App } from './App';

/**
 * The shell composes: a transport bar and both grids, with no socket.
 *
 * `autoConnect={false}` because the alternative is a WebSocket to nowhere and an
 * exponential-backoff reconnect loop running inside the test runner. What the grids *do* is
 * covered by the feed's own tests; AG Grid's internals are not this suite's business.
 */
describe('App', () => {
  it('lays out the transport bar and both grids', () => {
    render(<App autoConnect={false} />);

    expect(screen.getByRole('button', { name: 'Play' }).tagName).toBe('BUTTON');
    expect(screen.getByRole('region', { name: 'Order book' }).tagName).toBe('SECTION');
    expect(screen.getByRole('region', { name: 'Time and sales' }).tagName).toBe('SECTION');
  });
});
