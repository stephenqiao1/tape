import { expect, test } from '@playwright/test';
import { collectConsoleErrors, installFrameRecorder, loadGolden, waitForBook } from './helpers';

/**
 * The product is fully functional without the AI.
 *
 * That claim is made in docs/ai-architecture.md, and this is where it is checked against a running
 * stack rather than against a unit test's idea of one. The compose stack carries no API keys, so
 * "LLM offline" is the *default* state here, not a special mode -- which is the strongest form of
 * the test: if a narrative were load-bearing, nothing in this repository would work at all.
 *
 * Two halves, because "offline" can mean two different things and both have to be survivable:
 *
 *  - the engine has no provider configured (the stack's default), and
 *  - the narrative endpoints themselves are unreachable from the browser.
 *
 * The second is the one a unit test cannot reach: it is the client's own degradation path.
 */
test.describe('with the LLM offline', () => {
  const golden = loadGolden();
  const alertsUrl = `/api/alerts/${golden.symbol}/${golden.sessionDate}`;

  test('renders every alert with its evidence and a stated reason for the missing narrative', async ({
    page,
    request,
  }) => {
    const errors = collectConsoleErrors(page);
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    const engineUrl = process.env['TAPE_ENGINE_URL'] ?? 'http://localhost:8080';
    const alerts = (await (await request.get(engineUrl + alertsUrl)).json()) as {
      summary: string;
      evidence: Record<string, unknown>;
      narrative?: { status: string };
    }[];
    expect(alerts.length).toBeGreaterThan(0);

    // The alert is a fact the detectors produced; the narrative is an optional annotation on it.
    // Every one of these still carries its structured evidence with no provider configured.
    for (const alert of alerts) {
      expect(alert.summary).not.toBe('');
      expect(Object.keys(alert.evidence).length).toBeGreaterThan(0);
    }

    const grid = page.getByTestId('alert-grid');
    await expect(grid.locator('.ag-row').first()).toBeVisible();
    await expect(grid.locator('.ag-row')).not.toHaveCount(0);

    // Clicking still seeks, so the reviewer's actual workflow -- watch the book at that moment --
    // is intact without a model having said anything.
    await grid.locator('.ag-row').first().click();
    await expect(page.getByTestId('narrative-panel')).toBeVisible();

    // "No narrative" is a rendered state with a reason, not a blank. Which of the two states it
    // is depends on whether a narrate run has been over this session; both are legitimate here
    // and both must say something rather than nothing.
    const panel = page.getByTestId('narrative-panel');
    const unavailable = panel.getByTestId('narrative-unavailable');
    const never = panel.getByTestId('narrative-none');
    expect(
      (await unavailable.count()) + (await never.count()),
      'the narrative panel showed neither text nor a reason for having none',
    ).toBe(1);

    expect(errors).toEqual([]);
  });

  /**
   * The cost dashboard is an accounting view of an optional layer. If it cannot load, the alerts
   * and the book are unaffected -- the failure is confined to the panel that reports spending.
   */
  test('still renders alerts when the narrative endpoints are unreachable', async ({ page }) => {
    const errors = collectConsoleErrors(page);
    await installFrameRecorder(page);

    // Severed at the browser, so the engine is untouched and this is purely the client's path.
    await page.route('**/api/narratives/**', (route) => route.abort('connectionrefused'));

    await page.goto('/');
    await waitForBook(page);

    const grid = page.getByTestId('alert-grid');
    await expect(grid.locator('.ag-row').first()).toBeVisible();
    await expect(page.getByTestId('cost-empty')).toBeVisible();

    // The book is unaffected: it comes over the socket and has nothing to do with narratives.
    await expect(page.getByTestId('book-grid').locator('.ag-row').first()).toBeVisible();

    // A failed fetch is warned about, deliberately, so it is not silent -- but it must not throw.
    expect(errors.filter((message) => message.includes('pageerror'))).toEqual([]);
  });
});
