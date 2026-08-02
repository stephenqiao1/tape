import { expect, test } from '@playwright/test';
import {
  installFrameRecorder,
  killWebSocket,
  readLadder,
  readout,
  recordedFrames,
  waitForBook,
} from './helpers';

/**
 * A severed socket mid-playback: the viewer comes back and resynchronises.
 *
 * Not simulated with an offline flag -- `Network.emulateNetworkConditions({offline: true})` does
 * not sever an already-established WebSocket, which is a lesson this repository learned the hard
 * way while building the performance harness. The socket is closed from inside the page, with a
 * non-normal close code, because a client is right *not* to reconnect after a clean server-side
 * 1000 and reconnecting after one would be the bug.
 *
 * What must hold afterwards:
 *
 *  - the connection is open again, without anybody reloading;
 *  - a full SNAPSHOT arrives, because a fresh connection has no book to apply deltas to;
 *  - the ladder is populated again, i.e. the snapshot was applied and not merely received;
 *  - the viewer is put back where it was, rather than at the session open.
 */
test.describe('reconnect', () => {
  test('recovers from a severed socket and resynchronises the book', async ({ page }) => {
    await installFrameRecorder(page);
    await page.goto('/');
    await waitForBook(page);

    await page.getByRole('combobox', { name: /speed/i }).selectOption('100');
    await page.getByRole('button', { name: 'Play' }).click();
    await expect.poll(() => readout(page, 'State')).toBe('PLAYING');
    // Let it get somewhere, so "put back where it was" is a claim with content.
    await page.waitForTimeout(3_000);

    const framesBefore = (await recordedFrames(page)).length;
    const positionBefore = lastPosition(await recordedFrames(page));
    expect(positionBefore).toBeGreaterThan(0);

    await killWebSocket(page);

    await expect
      .poll(() => readout(page, 'Connection'), {
        message: 'the viewer never noticed the socket had gone',
        timeout: 20_000,
      })
      .not.toBe('open');

    await expect
      .poll(() => readout(page, 'Connection'), {
        message: 'the viewer never reconnected',
        // Reconnect is exponential backoff with jitter, so the first few attempts are quick but
        // the window has to allow for a slow one.
        timeout: 30_000,
      })
      .toBe('open');

    // A reconnect is a *new* replay -- one connection is one replay -- so the first thing the
    // client can legitimately apply is a full snapshot.
    await expect
      .poll(
        async () => {
          const frames = await recordedFrames(page);
          return frames.slice(framesBefore).filter((frame) => frame.type === 'SNAPSHOT').length;
        },
        { message: 'no resynchronising snapshot arrived after the reconnect', timeout: 20_000 },
      )
      .toBeGreaterThan(0);

    await expect
      .poll(async () => (await readLadder(page)).length, {
        message: 'the ladder was never repopulated after the reconnect',
        timeout: 20_000,
      })
      .toBeGreaterThan(0);

    // Restored, not restarted. The client replays its position, speed and playback state onto the
    // new replay; landing back at the session open would be a silent loss of the user's place.
    await expect
      .poll(async () => lastPosition(await recordedFrames(page)), {
        message: 'the reconnected replay did not resume near where the old one stopped',
        timeout: 20_000,
      })
      .toBeGreaterThanOrEqual(positionBefore);

    await expect
      .poll(async () => {
        const frames = await recordedFrames(page);
        const states = frames.slice(framesBefore).filter((frame) => frame.type === 'STATE');
        return states[states.length - 1]?.speed ?? 0;
      })
      .toBe(100);
  });
});

function lastPosition(frames: readonly { type: string; positionNanos?: number }[]): number {
  const states = frames.filter(
    (frame) => frame.type === 'STATE' && frame.positionNanos !== undefined,
  );
  return states[states.length - 1]?.positionNanos ?? 0;
}
