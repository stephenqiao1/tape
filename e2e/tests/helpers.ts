import { expect, type Page } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

/**
 * What the browser tests share: a way to see the wire, and a way to read the ladder.
 *
 * The recorder exists because the two most interesting properties of this system are not in the
 * DOM. "Frame sequence is monotonic" and "a dropped socket resynchronises with a snapshot" are
 * statements about the protocol, and asserting them through rendered prices would be asserting
 * something weaker and calling it the same thing.
 *
 * Nothing here changes the application. The recorder is an init script that wraps
 * {@link WebSocket} before any application code runs, so the viewer under test is the built
 * bundle that ships, with no test hook compiled into it.
 */

const HERE = dirname(fileURLToPath(import.meta.url));

export interface RecordedFrame {
  readonly type: string;
  readonly frameSeq: number;
  readonly sessionId?: string;
  readonly timestampNanos?: number;
  readonly state?: string;
  readonly positionNanos?: number;
  readonly speed?: number;
}

export interface GoldenLevel {
  readonly priceTicks: number;
  readonly shares: number;
}

export interface GoldenCase {
  readonly seq: number;
  /** Strings in the file: nanoseconds after midnight are past what JSON numbers hold exactly. */
  readonly timestampNanos: string;
  /**
   * A scrubber value that resolves to this message, or null for the session open.
   *
   * Not the message's own timestamp. The slider snaps to a millisecond grid, and most messages
   * have no grid point between them and the next one -- see e2e/scripts/make-golden.mjs.
   */
  readonly seekTargetNanos: string | null;
  readonly asks: readonly GoldenLevel[];
  readonly bids: readonly GoldenLevel[];
}

export interface Golden {
  readonly symbol: string;
  readonly sessionDate: string;
  readonly depth: number;
  readonly cases: readonly GoldenCase[];
}

export function loadGolden(): Golden {
  const path = join(HERE, '..', 'fixtures', 'golden-book.json');
  return JSON.parse(readFileSync(path, 'utf8')) as Golden;
}

export function goldenCase(golden: Golden, seq: number): GoldenCase {
  const found = golden.cases.find((entry) => entry.seq === seq);
  if (found === undefined) {
    throw new Error(
      `no golden case for seq ${String(seq)}; regenerate with pnpm --filter @tape/e2e golden`,
    );
  }
  return found;
}

declare global {
  interface Window {
    __tapeFrames?: RecordedFrame[];
    __tapeSockets?: WebSocket[];
    __tapeConsoleErrors?: string[];
  }
}

/**
 * Records every frame the page receives, and keeps a handle on the sockets.
 *
 * Must be installed before navigation: it replaces the global constructor, and anything that
 * captured the original first would bypass it.
 */
export async function installFrameRecorder(page: Page): Promise<void> {
  await page.addInitScript(() => {
    window.__tapeFrames = [];
    window.__tapeSockets = [];
    const Original = window.WebSocket;

    class RecordingWebSocket extends Original {
      constructor(url: string | URL, protocols?: string | string[]) {
        super(url, protocols);
        window.__tapeSockets?.push(this);
        this.addEventListener('message', (event: MessageEvent) => {
          if (typeof event.data !== 'string') {
            return;
          }
          try {
            const parsed: unknown = JSON.parse(event.data);
            if (parsed !== null && typeof parsed === 'object') {
              window.__tapeFrames?.push(parsed as RecordedFrame);
            }
          } catch {
            // A frame the viewer itself would reject. Left out of the record rather than thrown:
            // the viewer's own handling of malformed frames is its tests' subject, not this one's.
          }
        });
      }
    }
    window.WebSocket = RecordingWebSocket as unknown as typeof WebSocket;
  });
}

/** Frames received so far, oldest first. */
export function recordedFrames(page: Page): Promise<RecordedFrame[]> {
  return page.evaluate(() => window.__tapeFrames ?? []);
}

export async function clearRecordedFrames(page: Page): Promise<void> {
  await page.evaluate(() => {
    window.__tapeFrames = [];
  });
}

/**
 * Severs the live socket the way a network does, not the way a tidy shutdown does.
 *
 * Close code 4000 rather than 1000: a normal closure is a server saying "we are done" and the
 * client is right not to reconnect after one. What is being tested is the other case.
 */
export async function killWebSocket(page: Page): Promise<void> {
  await page.evaluate(() => {
    for (const socket of window.__tapeSockets ?? []) {
      if (socket.readyState === WebSocket.OPEN) {
        socket.close(4000, 'e2e: severed');
      }
    }
  });
}

/** Collects console errors and page exceptions for the life of the page. */
export function collectConsoleErrors(page: Page): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') {
      errors.push(message.text());
    }
  });
  page.on('pageerror', (error) => {
    errors.push(`pageerror: ${error.message}`);
  });
  return errors;
}

/** A rendered ladder row, read back into the units the golden file is in. */
export interface LadderRow {
  readonly side: 'BUY' | 'SELL';
  readonly priceTicks: number;
  readonly shares: number;
}

/**
 * The inverse of the viewer's own price formatter.
 *
 * `formatPrice` renders ticks of 1/10000 of a dollar and drops the sub-cent pair when both digits
 * are zero, so `585.33` and `585.3312` are both possible. Parsing by padding the fraction back to
 * four digits is exact; multiplying a parsed float by 10000 would not be, which is the whole
 * reason the viewer does not do it either.
 */
export function priceToTicks(rendered: string): number {
  const [whole, fraction = ''] = rendered.trim().split('.');
  return Number(whole) * 10_000 + Number((fraction + '0000').slice(0, 4));
}

/** The ladder as rendered: asks first (descending), then bids (descending). */
export async function readLadder(page: Page): Promise<LadderRow[]> {
  return page
    .evaluate(() => {
      // `.ag-row` directly, not through `.ag-center-cols-container`: that wrapper's class is an AG
      // Grid internal and is not what v36 renders, so scoping to it silently matches nothing.
      const rows = document.querySelectorAll('[data-testid="book-grid"] .ag-row');
      const read: { side: 'BUY' | 'SELL'; price: string; shares: string; index: number }[] = [];
      for (const row of rows) {
        const price = row.querySelector('[col-id="priceTicks"]')?.textContent ?? '';
        const shares = row.querySelector('[col-id="shares"]')?.textContent ?? '';
        if (price === '' || shares === '') {
          continue;
        }
        read.push({
          side: row.classList.contains('book-row-bid') ? 'BUY' : 'SELL',
          price,
          shares,
          // Virtualised rows are in DOM order, not ladder order. row-index is the sorted position.
          index: Number(row.getAttribute('row-index') ?? '0'),
        });
      }
      read.sort((a, b) => a.index - b.index);
      return read;
    })
    .then((read) =>
      read.map((row) => ({
        side: row.side,
        priceTicks: priceToTicks(row.price),
        shares: Number(row.shares.replace(/,/g, '')),
      })),
    );
}

/**
 * The top {@code depth} levels of each side, nearest the touch outward.
 *
 * The ladder renders as one price-descending list, so the asks nearest the touch are at the
 * *bottom* of the ask block and the bids nearest are at the top of the bid block.
 */
export function topOfBook(ladder: readonly LadderRow[], depth: number) {
  const asks = ladder
    .filter((row) => row.side === 'SELL')
    .reverse()
    .slice(0, depth);
  const bids = ladder.filter((row) => row.side === 'BUY').slice(0, depth);
  return { asks, bids };
}

/**
 * One of the transport bar's readouts, by its label.
 *
 * The bar is a description list, so the value is the {@code <dd>} following the {@code <dt>} with
 * that text. Read through the document rather than through a test id: what a user sees is the
 * label and the value beside it, and that is what this asserts on (AGENTS.md §2).
 */
export async function readout(page: Page, label: string): Promise<string> {
  return page.evaluate((wanted) => {
    for (const term of document.querySelectorAll('.transport-readouts dt')) {
      if (term.textContent?.trim() === wanted) {
        return term.nextElementSibling?.textContent?.trim() ?? '';
      }
    }
    return '';
  }, label);
}

/** Waits until the viewer has a session and a book on screen. */
export async function waitForBook(page: Page): Promise<void> {
  await expect
    .poll(() => readout(page, 'Connection'), {
      message: 'the socket never opened',
      timeout: 30_000,
    })
    .toBe('open');
  await expect
    .poll(async () => (await readLadder(page)).length, {
      message: 'the ladder never rendered any levels',
      timeout: 30_000,
    })
    .toBeGreaterThan(0);
}

/** The session clock, as `HH:MM:SS.mmm`. */
export async function sessionClock(page: Page): Promise<string> {
  return (await page.getByLabel('Session time').textContent())?.trim() ?? '';
}

/**
 * Drives the scrubber to a timestamp.
 *
 * {@code fill} then {@code blur}: the range input commits its seek on pointer-up, key-up or blur,
 * and blur is the only one of the three that a programmatic value change reaches. The value has to
 * be on the input's own step grid or the browser snaps it -- which is why the golden file carries
 * a {@code seekTargetNanos} rather than the message's own timestamp.
 */
export async function scrubTo(page: Page, timestampNanos: string): Promise<void> {
  const slider = page.getByLabel('Session position');
  await slider.fill(timestampNanos);
  await slider.blur();
}
