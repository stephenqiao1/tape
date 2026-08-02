import { expect, test } from '@playwright/test';
import {
  collectConsoleErrors,
  installFrameRecorder,
  loadGolden,
  readLadder,
  readout,
  scrubTo,
  sessionClock,
  topOfBook,
  waitForBook,
} from './helpers';

/**
 * Scrubbing to an instant produces the book of that instant.
 *
 * This is the assertion the seek path exists for. The engine reaches a target by decoding the
 * nearest earlier snapshot and replaying forward, never by replaying the day -- so "the book after
 * a seek equals the book a full replay would have produced" is a claim that can quietly stop being
 * true, and the only honest check is against the vendor's own file.
 *
 * The two cases are deliberately mid-interval: the snapshot interval is 10,000 messages, so both
 * land between snapshots and exercise the forward replay rather than just a snapshot decode.
 */
test.describe('scrub', () => {
  const golden = loadGolden();

  for (const expected of golden.cases.filter((entry) => entry.seekTargetNanos !== null)) {
    test(`lands on the vendor's book at message ${String(expected.seq)}`, async ({ page }) => {
      const errors = collectConsoleErrors(page);
      await installFrameRecorder(page);
      await page.goto('/');
      await waitForBook(page);

      const before = await sessionClock(page);
      await scrubTo(page, expected.seekTargetNanos as string);

      // The clock is the observable signal that the seek was applied, so wait on it rather than
      // on a duration -- the command is queued and lands on the replay's own tick thread.
      await expect
        .poll(() => sessionClock(page), { message: 'the session clock never moved' })
        .not.toBe(before);

      await expect
        .poll(async () => topOfBook(await readLadder(page), golden.depth).asks[0]?.priceTicks, {
          message: 'the ladder never settled on the sought book',
        })
        .toBe(expected.asks[0]?.priceTicks);

      const { asks, bids } = topOfBook(await readLadder(page), golden.depth);
      expect(asks).toEqual(expected.asks.map((level) => ({ side: 'SELL', ...level })));
      expect(bids).toEqual(expected.bids.map((level) => ({ side: 'BUY', ...level })));

      // A seek does not start playback. A viewer that began running after a scrub would carry the
      // reviewer past whatever they scrubbed to look at.
      expect(await readout(page, 'State')).toBe('STOPPED');
      expect(errors).toEqual([]);
    });
  }

  /**
   * Seeking backwards is the case that catches a source which can only move forward.
   *
   * Cheap to get wrong -- a cursor that is only ever advanced works perfectly until someone drags
   * a scrubber left -- and invisible unless something asserts it.
   */
  test('seeks backwards as exactly as it seeks forwards', async ({ page }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    const [earlier, later] = golden.cases.filter((entry) => entry.seekTargetNanos !== null);
    if (earlier === undefined || later === undefined) {
      throw new Error('the golden file needs at least two seekable cases');
    }

    await scrubTo(page, later.seekTargetNanos as string);
    await expect
      .poll(async () => topOfBook(await readLadder(page), golden.depth).asks[0]?.priceTicks)
      .toBe(later.asks[0]?.priceTicks);

    await scrubTo(page, earlier.seekTargetNanos as string);
    await expect
      .poll(async () => topOfBook(await readLadder(page), golden.depth).asks[0]?.priceTicks, {
        message: 'seeking backwards did not restore the earlier book',
      })
      .toBe(earlier.asks[0]?.priceTicks);

    const { asks, bids } = topOfBook(await readLadder(page), golden.depth);
    expect(asks).toEqual(earlier.asks.map((level) => ({ side: 'SELL', ...level })));
    expect(bids).toEqual(earlier.bids.map((level) => ({ side: 'BUY', ...level })));
  });
});
