import { expect, test } from '@playwright/test';
import {
  collectConsoleErrors,
  installFrameRecorder,
  readout,
  recordedFrames,
  waitForBook,
} from './helpers';

/**
 * Ten seconds at 100x, watching the wire rather than the pixels.
 *
 * Frame sequence monotonicity is a protocol property and is not rendered anywhere, so this reads
 * the frames the page actually received through the recorder installed before navigation. The
 * viewer under test is the shipped bundle; nothing about it knows this test exists.
 *
 * At 100x the engine coalesces a hundred seconds of session time into each wall-clock second and
 * emits one aggregated frame per tick. What must hold is that the sequence never repeats and never
 * goes backwards -- a gap is legal and means frames were dropped, which is asserted separately.
 */
test.describe('playback at 100x', () => {
  const PLAY_SECONDS = 10;

  test('keeps its frame sequence monotonic and the console clean', async ({ page }) => {
    const errors = collectConsoleErrors(page);
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    await page.getByRole('combobox', { name: /speed/i }).selectOption('100');
    await expect.poll(() => readout(page, 'State')).toBe('STOPPED');

    await page.getByRole('button', { name: 'Play' }).click();
    await expect
      .poll(() => readout(page, 'State'), { message: 'playback never started' })
      .toBe('PLAYING');

    const startedAt = Date.now();
    // The one deliberate wait in the suite. "Play for ten seconds" is the requirement; there is no
    // observable condition that means "ten seconds of playback have happened" other than the time.
    await page.waitForTimeout(PLAY_SECONDS * 1_000);
    const playedMillis = Date.now() - startedAt;

    await page.getByRole('button', { name: 'Pause' }).click();
    await expect.poll(() => readout(page, 'State')).toBe('PAUSED');

    const frames = await recordedFrames(page);
    const sequences = frames.map((frame) => frame.frameSeq);

    expect(sequences.length).toBeGreaterThan(PLAY_SECONDS * 5);
    for (let i = 1; i < sequences.length; i++) {
      expect(
        sequences[i],
        `frame ${String(i)} of ${String(sequences.length)} went backwards`,
      ).toBeGreaterThan(sequences[i - 1] as number);
    }

    // The engine ticks at 50 ms, so ten seconds of playback is on the order of two hundred frames.
    // Far fewer would mean it was not actually running, and the monotonicity check above would
    // have passed vacuously on a handful of frames.
    expect(sequences.length).toBeGreaterThan((playedMillis / 1_000) * 10);

    // Session time advanced by roughly the speed multiple. Loose bounds on purpose: the assertion
    // is "it ran at about 100x", not a benchmark, and a CI runner is not a quiet machine.
    const states = frames.filter(
      (frame) => frame.type === 'STATE' && frame.positionNanos !== undefined,
    );
    const first = states[0]?.positionNanos ?? 0;
    const last = states[states.length - 1]?.positionNanos ?? 0;
    const sessionSecondsCovered = (last - first) / 1e9;
    expect(sessionSecondsCovered).toBeGreaterThan(PLAY_SECONDS * 100 * 0.5);

    expect(errors).toEqual([]);
  });

  /**
   * A client that keeps up is never resynchronised.
   *
   * The drop-and-resync path is correct behaviour under backpressure, but a browser with nothing
   * else to do at 100x should not be triggering it. If this starts failing, the engine has become
   * slower to serve or the client slower to drain, and the load test is where to look next.
   */
  test('does not drop frames on a client that is keeping up', async ({ page }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    await page.getByRole('combobox', { name: /speed/i }).selectOption('100');
    await page.getByRole('button', { name: 'Play' }).click();
    await expect.poll(() => readout(page, 'State')).toBe('PLAYING');
    await page.waitForTimeout(5_000);
    await page.getByRole('button', { name: 'Pause' }).click();

    const frames = await recordedFrames(page);
    const sequences = frames.map((frame) => frame.frameSeq);
    const gaps = sequences.filter(
      (value, index) => index > 0 && value !== (sequences[index - 1] as number) + 1,
    );

    expect(gaps, `frame sequence had ${String(gaps.length)} gaps, so frames were dropped`).toEqual(
      [],
    );
    await expect(page.getByText('Frames dropped')).toHaveCount(0);
  });
});
