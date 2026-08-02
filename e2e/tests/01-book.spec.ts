import { expect, test } from '@playwright/test';
import {
  collectConsoleErrors,
  goldenCase,
  installFrameRecorder,
  loadGolden,
  readLadder,
  readout,
  topOfBook,
  waitForBook,
} from './helpers';

/**
 * The session loads and the ladder shows the right book.
 *
 * "Right" means the vendor's own orderbook file, not anything this repository computed. The
 * expectations in `fixtures/golden-book.json` come straight off the LOBSTER extract, so this test
 * fails if the engine, the protocol, the client's delta application or the grid's rendering is
 * wrong -- which is the whole point of running it end to end rather than asserting each in
 * isolation.
 */
test.describe('book', () => {
  const golden = loadGolden();

  test('renders the session open with the top of book the vendor recorded', async ({ page }) => {
    const errors = collectConsoleErrors(page);
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    // The viewer opens paused at the first message, so this is the book after message 1 and
    // nothing has been replayed on top of it.
    expect(await readout(page, 'State')).toBe('STOPPED');
    expect(await readout(page, 'Session')).toBe(`${golden.symbol} ${golden.sessionDate}`);

    const expected = goldenCase(golden, 1);
    const { asks, bids } = topOfBook(await readLadder(page), golden.depth);

    expect(asks).toEqual(expected.asks.map((level) => ({ side: 'SELL', ...level })));
    expect(bids).toEqual(expected.bids.map((level) => ({ side: 'BUY', ...level })));
    expect(errors).toEqual([]);
  });

  /**
   * The one invariant the whole ladder rests on.
   *
   * The grid keys rows by price and holds asks above bids with a single descending sort, which is
   * only correct because the engine refuses to produce a crossed book. If that ever stopped being
   * true the ladder would interleave silently, so it is asserted rather than assumed.
   */
  test('never renders a crossed book', async ({ page }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    const ladder = await readLadder(page);
    const lowestAsk = Math.min(
      ...ladder.filter((row) => row.side === 'SELL').map((r) => r.priceTicks),
    );
    const highestBid = Math.max(
      ...ladder.filter((row) => row.side === 'BUY').map((r) => r.priceTicks),
    );

    expect(lowestAsk).toBeGreaterThan(highestBid);
  });
});
