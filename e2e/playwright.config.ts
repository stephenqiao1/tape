import { defineConfig, devices } from '@playwright/test';

/**
 * Browser tests against the stack in Docker Compose.
 *
 * The stack is *not* started by Playwright's `webServer`. It is four containers, an ingest of four
 * hundred thousand rows and a detector pass, and `scripts/stack.sh up` is the one command that
 * builds the artifacts, brings them up in the right order and waits until the session is queryable.
 * Duplicating a fraction of that here would give a second, weaker definition of "the stack is
 * ready" and the tests would flake against whichever one was wrong.
 *
 * Run:
 *   scripts/stack.sh up
 *   pnpm --filter @tape/e2e test
 */

/** Where the compose stack publishes the viewer. Overridable so a dev server can be pointed at. */
const WEB_URL = process.env['TAPE_WEB_URL'] ?? 'http://localhost:5173';

export default defineConfig({
  testDir: './tests',

  /**
   * Serial, and one worker.
   *
   * Not a limitation being worked around -- it is the subject. These tests drive replays through a
   * shared engine, and two specs playing at 100x at once would contend for the same tick threads
   * and make "no frames were dropped" a statement about the test runner rather than about the
   * engine. The load test is where concurrency is deliberately applied.
   */
  fullyParallel: false,
  workers: 1,

  /**
   * No retries.
   *
   * A flaky end-to-end test is a broken one (AGENTS.md §2), and a retry is how a real intermittent
   * failure gets to look green for six months. Everything here waits on an observable condition
   * rather than on a duration, so a failure means something actually failed.
   */
  retries: 0,

  // Playing at 100x for ten seconds plus setup is the longest case; this leaves generous headroom
  // without letting a genuinely hung test hold CI for its whole budget.
  timeout: 90_000,
  expect: { timeout: 15_000 },

  reporter: process.env['CI'] ? [['list'], ['html', { open: 'never' }]] : [['list']],

  use: {
    baseURL: WEB_URL,
    // Artefacts only from failures. A trace per passing test is hundreds of megabytes of CI
    // storage nobody opens.
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'off',
    actionTimeout: 15_000,
  },

  projects: [
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'], viewport: { width: 1600, height: 1200 } },
    },
  ],
});
