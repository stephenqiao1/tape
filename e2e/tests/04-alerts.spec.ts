import { expect, test } from '@playwright/test';
import {
  collectConsoleErrors,
  installFrameRecorder,
  loadGolden,
  readout,
  recordedFrames,
  waitForBook,
} from './helpers';

/**
 * Clicking an alert puts the reviewer half a second before the pattern, stopped.
 *
 * Both halves matter and both are easy to lose. Landing *on* the first message drops a reviewer at
 * the instant it started with nothing yet on screen to compare against; landing there still
 * playing means the pattern is over before it can be watched, and at any speed above 1x it is over
 * immediately.
 */
test.describe('alerts', () => {
  const golden = loadGolden();

  /** Kept in step with SEEK_LEAD_NANOS in apps/web/src/components/AlertGrid.tsx. */
  const SEEK_LEAD_NANOS = 500_000_000;

  test('seeks to 500 ms before the pattern and pauses', async ({ page, request }) => {
    const errors = collectConsoleErrors(page);
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    // The alert the viewer will show first, taken from the engine rather than read off the screen:
    // the expectation has to come from the source of truth, not from the thing under test.
    const response = await request.get(
      `${process.env['TAPE_ENGINE_URL'] ?? 'http://localhost:8080'}` +
        `/api/alerts/${golden.symbol}/${golden.sessionDate}`,
    );
    expect(response.ok()).toBe(true);
    const alerts = (await response.json()) as { timestampStartNanos: number; summary: string }[];
    expect(alerts.length, 'the session has no alerts; the scan did not run').toBeGreaterThan(0);

    const grid = page.getByTestId('alert-grid');
    await expect(grid.locator('.ag-row').first()).toBeVisible();

    // Chronological by default, so the first row is the earliest alert.
    const earliest = alerts.reduce((a, b) =>
      a.timestampStartNanos <= b.timestampStartNanos ? a : b,
    );
    const expectedPositionNanos = earliest.timestampStartNanos - SEEK_LEAD_NANOS;

    await grid.locator('.ag-row').first().click();

    await expect
      .poll(() => readout(page, 'State'), { message: 'clicking an alert left playback running' })
      .toBe('STOPPED');

    // Asserted on the wire rather than on the rendered clock: the clock shows milliseconds, and
    // "500 ms before" is a claim about nanoseconds that a millisecond readout cannot make.
    await expect
      .poll(
        async () => {
          const states = (await recordedFrames(page)).filter((frame) => frame.type === 'STATE');
          return states[states.length - 1]?.positionNanos ?? -1;
        },
        { message: 'the replay never reported a position at the alert' },
      )
      .toBe(expectedPositionNanos);

    expect(errors).toEqual([]);
  });

  test('marks the selected alert and shows its detector and summary', async ({ page }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    const grid = page.getByTestId('alert-grid');
    const firstRow = grid.locator('.ag-row').first();
    await expect(firstRow).toBeVisible();
    const summary = (await firstRow.locator('[col-id="summary"]').textContent())?.trim() ?? '';
    expect(summary).not.toBe('');

    await firstRow.click();

    // The selection is shared state: the grid row and the scrub-bar marker have to agree, or a
    // reviewer cannot tell which alert they are looking at.
    await expect(grid.locator('.alert-row-selected')).toHaveCount(1);
    await expect(page.locator('.alert-marker-selected')).toHaveCount(1);
    await expect(page.getByTestId('narrative-panel')).toContainText(summary);
  });

  /** Every alert is a marker, so the bar is a picture of the whole day rather than of one alert. */
  test('draws a marker for every alert in the session', async ({ page, request }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    const response = await request.get(
      `${process.env['TAPE_ENGINE_URL'] ?? 'http://localhost:8080'}` +
        `/api/alerts/${golden.symbol}/${golden.sessionDate}`,
    );
    const alerts = (await response.json()) as unknown[];

    await expect(page.locator('.alert-marker')).toHaveCount(alerts.length);
  });
});
