import { defineConfig, devices } from '@playwright/test';

/**
 * The demo recorder. Not a test suite.
 *
 * Playwright is here for one reason: it is the only thing in this repository that can drive a real
 * browser against the real stack and hand back a video of what happened. Nothing under
 * {@link ../tests} is affected -- that config has `video: 'off'` and a different `testDir`, so the
 * recorder cannot be picked up by `pnpm e2e` and its deliberate pauses cannot slow CI down.
 *
 * The distinction matters beyond tidiness. `AGENTS.md` §2 forbids sleeps in tests because a test
 * that waits on a duration is a test that will eventually wait on the wrong one. A recorder is the
 * opposite: it waits on durations *on purpose*, because the artefact is something a person watches
 * and a person cannot read a ladder that updates and moves on in 40 ms. So the pauses here are the
 * product, not a workaround -- and they are quarantined where they cannot become a flaky test.
 *
 * Run:
 *   scripts/stack.sh up
 *   pnpm demo
 */

const WEB_URL = process.env['TAPE_WEB_URL'] ?? 'http://localhost:5173';

/**
 * 1280x800, not the 1600x1200 the tests use.
 *
 * A README GIF is read at a few hundred pixels wide on a phone. Recording at a large viewport and
 * scaling down makes text illegible at exactly the size most people will see it, so the recording
 * is framed for its destination rather than downsampled into it.
 */
const VIEWPORT = { width: 1280, height: 800 };

export default defineConfig({
  testDir: '.',
  fullyParallel: false,
  workers: 1,
  retries: 0,

  // The walkthrough is paced for a human, so it is minutes rather than seconds by design.
  timeout: 360_000,
  expect: { timeout: 20_000 },

  reporter: [['list']],

  use: {
    baseURL: WEB_URL,
    trace: 'off',
    screenshot: 'off',
    video: { mode: 'on', size: VIEWPORT },
    actionTimeout: 20_000,
  },

  outputDir: 'output',

  projects: [
    {
      name: 'demo',
      use: { ...devices['Desktop Chrome'], viewport: VIEWPORT },
    },
  ],
});
