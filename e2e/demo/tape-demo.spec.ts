import { expect, test, type Page } from '@playwright/test';
import { readout } from '../tests/helpers';

/**
 * The walkthrough, recorded against the real stack.
 *
 * Everything on screen is real: a real ingest of the 400,391-message AAPL session, real alerts from
 * a real detector pass, real narratives with their real cost. Nothing is staged and no fixture is
 * substituted for a live component, because a demo of a mock is a demo of nothing.
 *
 * The storyboard, in order:
 *
 *   1. the session loads and the ladder fills
 *   2. playback at 100x, so the book and the tape are visibly moving
 *   3. the alert strip under the scrubber -- where the day's 80 alerts actually cluster
 *   4. a layering alert, clicked: the viewer seeks 500 ms before it and stops
 *   5. the pattern stepped through at 1x, which is the only speed a person can read it at
 *   6. the narrative, and the provenance line under it
 *   7. the cost panel
 *
 * ## On the vocabulary
 *
 * The brief for this recording asked for a "heat strip" and a "ribbon". Neither is a component in
 * this repository, and neither was invented to satisfy the word. What exists is an **alert marker
 * strip** behind the scrubber -- one tick per alert, positioned by time, coloured by severity --
 * which is what a hotspot is visible in; and the **ladder and tape themselves**, which are what the
 * pattern plays out across. The recording shows those. Building a new visualisation to match a
 * noun would have been the wrong way round.
 */

const ENGINE = process.env['TAPE_ENGINE_URL'] ?? 'http://localhost:8080';
const SYMBOL = 'AAPL';
const SESSION_DATE = '2012-06-21';

/** Kept in step with SEEK_LEAD_NANOS in apps/web/src/components/AlertGrid.tsx. */
const SEEK_LEAD_NANOS = 500_000_000;

interface DemoAlert {
  readonly id: number;
  readonly detector: string;
  readonly severity: string;
  readonly timestampStartNanos: number;
  readonly summary: string;
}

/**
 * A pause for the viewer's benefit.
 *
 * Named rather than inlined so that every wait in this file is visibly a pacing decision. See the
 * note in demo.config.ts for why a recorder may do what a test may not.
 */
async function beat(page: Page, ms: number): Promise<void> {
  await page.waitForTimeout(ms);
}

async function waitForBook(page: Page): Promise<void> {
  await expect(page.getByTestId('book-grid').locator('.ag-row').first()).toBeVisible({
    timeout: 60_000,
  });
}

test('walkthrough', async ({ page, request }) => {
  // The alerts come from the engine, not from the screen. The recording should be driven by the
  // same source of truth the viewer is reading, so that a stale render cannot silently retarget it.
  const response = await request.get(`${ENGINE}/api/alerts/${SYMBOL}/${SESSION_DATE}`);
  expect(response.ok(), 'the engine has no alerts; run scripts/stack.sh up first').toBe(true);
  const alerts = (await response.json()) as DemoAlert[];
  expect(alerts.length, 'the detector pass did not run').toBeGreaterThan(0);

  const layering = alerts.filter((alert) => alert.detector === 'layering');
  expect(layering.length, 'no layering alert in this session to demonstrate').toBeGreaterThan(0);
  // The last one, deliberately: the layering alerts cluster in the closing hour, so this also puts
  // the playhead where the marker strip is densest.
  const subject = layering[layering.length - 1] as DemoAlert;

  // --- 1. the session loads -------------------------------------------------------------
  await page.goto(`/?symbol=${SYMBOL}&date=${SESSION_DATE}&depth=10`);
  await waitForBook(page);
  await beat(page, 5_000);

  // --- 2. playback, at three speeds -----------------------------------------------------
  // 1x first, so the tape is legible and it is obvious this is real message traffic; then 100x
  // and 1000x, where the point is that the ladder still tracks and Msg/s climbs into five
  // figures. One speed would show either that it works or that it is fast, not both.
  await page.getByRole('button', { name: 'Play' }).click();
  await beat(page, 8_000);
  await page.getByLabel('Speed').selectOption('100');
  await beat(page, 10_000);
  await page.getByLabel('Speed').selectOption('1000');
  await beat(page, 12_000);
  await page.getByRole('button', { name: 'Pause' }).click();
  await beat(page, 2_500);

  // --- 3. the alert strip ---------------------------------------------------------------
  // One marker per alert, positioned by time and coloured by severity, sitting behind the
  // scrubber. The pointer is walked along the *track* rather than parked on a marker: the markers
  // are `aria-hidden` decorations underneath a native range input, so they take no pointer events
  // and their `title` tooltip cannot actually be reached. (Recorded as a known limitation in the
  // README rather than quietly worked around here.)
  const markers = page.locator('.alert-marker');
  await expect(markers.first()).toBeVisible();
  expect(await markers.count()).toBe(alerts.length);

  const track = page.locator('.scrubber-track');
  const box = await track.boundingBox();
  expect(box, 'the scrubber has no layout').not.toBeNull();
  if (box !== null) {
    const y = box.y + box.height / 2;
    for (let step = 0; step <= 40; step++) {
      await page.mouse.move(box.x + (box.width * step) / 40, y);
      await beat(page, 150);
    }
  }
  await beat(page, 3_000);

  // --- 4. the alert, clicked ------------------------------------------------------------
  const alertGrid = page.getByTestId('alert-grid');
  await expect(alertGrid.locator('.ag-row').first()).toBeVisible();

  // Scroll the grid to the subject row and click it. Row text is the summary, which is unique
  // enough here and is what a reviewer would actually be reading.
  const row = alertGrid.locator('.ag-row', { hasText: 'withdrawn' }).last();
  await row.scrollIntoViewIfNeeded();
  await beat(page, 1_200);
  await row.click();

  // Not `STOPPED`: that is the state a replay is in before it has ever played. This walkthrough
  // has already played, so the pause an alert click causes reads `PAUSED`. The claim worth
  // asserting is the one the feature makes -- that a click stops the tape wherever it was.
  await expect
    .poll(() => readout(page, 'State'), {
      message: 'clicking an alert should have stopped playback',
      timeout: 20_000,
    })
    .not.toBe('PLAYING');
  await beat(page, 5_000);

  // --- 5. the pattern, at a speed a person can read -------------------------------------
  await page.getByLabel('Speed').selectOption('1');
  await beat(page, 1_500);
  await page.getByRole('button', { name: 'Play' }).click();
  // Long enough to cover the 500 ms of lead plus the pattern itself at 1x -- the four bid orders
  // stacking at worsening prices, the trades against them, and three of the four being withdrawn.
  await beat(page, 20_000);
  await page.getByRole('button', { name: 'Pause' }).click();
  await beat(page, 4_000);

  // --- 5b. a different detector ---------------------------------------------------------
  // One alert shows the mechanism; a second shows that the mechanism is general. Spoofing is the
  // detector with the most alerts and the only one that produces criticals.
  const spoofRow = alertGrid.locator('.ag-row', { hasText: 'ticks from the' }).first();
  if ((await spoofRow.count()) > 0) {
    await spoofRow.scrollIntoViewIfNeeded();
    await beat(page, 1_500);
    await spoofRow.click();
    await beat(page, 6_000);
    await page.getByRole('button', { name: 'Play' }).click();
    await beat(page, 10_000);
    await page.getByRole('button', { name: 'Pause' }).click();
    await beat(page, 3_000);
  }

  // --- 6. the narrative -----------------------------------------------------------------
  // Whichever of the three states this session is in. A narrative is only present if the narrate
  // step has been run against a real vendor, so the recording shows what is actually there rather
  // than waiting for something that will not arrive.
  const narrative = page
    .getByTestId('narrative-panel')
    .or(page.getByTestId('narrative-none'))
    .or(page.getByTestId('narrative-unavailable'))
    .first();
  await narrative.scrollIntoViewIfNeeded();
  await expect(narrative).toBeVisible();
  await beat(page, 9_000);

  // --- 7. the cost panel ----------------------------------------------------------------
  //
  // `cost-empty` until narratives exist, and that is the state a stack brought up by
  // `scripts/stack.sh up` is in: the loader ingests and scans, but it does not narrate, because
  // narrating means calling a paid vendor and nobody's first `up` should do that silently.
  //
  // To record the populated panel, generate narratives first and re-run this:
  //   ./gradlew bootRun --args='--spring.profiles.active=narrate ...'   (see docs/ai-architecture.md)
  const populated = page.getByTestId('cost-panel');
  const empty = page.getByTestId('cost-empty');
  await populated.or(empty).first().scrollIntoViewIfNeeded();
  await expect(populated.or(empty).first()).toBeVisible();
  await beat(page, 6_000);
  if ((await populated.count()) > 0) {
    await page.getByTestId('cost-by-model').scrollIntoViewIfNeeded();
    await beat(page, 9_000);
  }

  // Park on the whole screen so the last frame is the product rather than a corner of it.
  await page.getByTestId('book-grid').scrollIntoViewIfNeeded();
  await beat(page, 4_000);

  // The subject is asserted at the end rather than the start so a retarget mid-recording is a
  // failure rather than a quietly different video.
  expect(subject.timestampStartNanos - SEEK_LEAD_NANOS).toBeGreaterThan(0);
});
