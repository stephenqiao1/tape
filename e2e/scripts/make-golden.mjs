// Derives e2e/fixtures/golden-book.json from the LOBSTER session in data/.
//
// The expectations the browser tests assert against are the vendor's own orderbook file, not
// anything this repository computed. That is the point: a golden built from the engine's output
// would pass however wrong the engine was, and would keep passing when it got wronger.
//
//   node e2e/scripts/make-golden.mjs
//
// Regenerating is a deliberate act (AGENTS.md §2). If the output of this changes, either the
// vendor data changed -- it cannot; the fetch script pins SHA-256 digests -- or the selection
// below changed, and the commit body has to say which and why.

import { createReadStream, writeFileSync, existsSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = join(HERE, '..', '..');

const SYMBOL = 'AAPL';
const SESSION_DATE = '2012-06-21';
const BASENAME = 'AAPL_2012-06-21_34200000_57600000';
const DATA_DIR = join(REPO_ROOT, 'data', 'raw', 'nasdaq', SYMBOL, SESSION_DATE);

/**
 * Levels per side that the tests assert.
 *
 * Five, not ten. docs/data-format.md §10 records that a level-10 extract only reconstructs nine
 * levels exactly -- the tenth is the vendor's, on the vendor's authority, because messages that
 * would have affected it fall outside the window. Asserting at five stays well inside the region
 * where the book is this repository's own claim.
 */
const DEPTH = 5;

/**
 * Where to look for cases. The exact seq used is searched forward from each of these.
 *
 * Forward, because not every message can be seeked to through the viewer's scrubber -- see
 * {@link seekTargetFor}. Hard-coding a seq that happened to work would be a golden file that
 * silently stops meaning what it says the day the search rule changes.
 */
const CASE_STARTS = [
  // Far enough in that a seek has to walk from a snapshot rather than from the anchor. The
  // snapshot interval is 10,000 messages, so this lands mid-interval and exercises the forward
  // replay, not just the snapshot decode.
  12_345,
  // A second, deeper one, so a seek that is accidentally correct only near the start fails here.
  75_000,
];

/** The session open: the first book a viewer sees on connect. Never seeked to, so never searched. */
const OPEN_SEQ = 1;

/** How far forward to look for a seekable message before giving up. */
const SEARCH_WINDOW = 500;

/**
 * The scrubber's step, in nanoseconds. Must match PositionControls.
 *
 * The slider's values are {@code firstTimestampNanos + k * step}; a browser snaps anything else
 * onto that grid. A golden case therefore has to name a timestamp that is *on* the grid and that
 * still resolves to the intended message, or the test would seek somewhere the engine reads as a
 * different instant and fail for a reason that has nothing to do with the book.
 */
const SCRUB_STEP_NANOS = 1_000_000n;

const NANOS_PER_SECOND = 1_000_000_000n;

/** LOBSTER's timestamp is seconds-after-midnight with a fractional part. Parsed without a float. */
function toNanos(field) {
  const [whole, fraction = ''] = field.split('.');
  const padded = (fraction + '000000000').slice(0, 9);
  return BigInt(whole) * NANOS_PER_SECOND + BigInt(padded);
}

async function readSelected(path, wanted) {
  const rows = new Map();
  const stream = createInterface({ input: createReadStream(path), crlfDelay: Infinity });
  let seq = 0;
  for await (const line of stream) {
    seq++;
    // One past the largest wanted seq, so the timestamp *after* each case is available for the
    // uniqueness check below.
    if (wanted.has(seq)) {
      rows.set(seq, line);
    }
    if (seq > Math.max(...wanted)) {
      break;
    }
  }
  return rows;
}

/**
 * One orderbook row to top-of-book levels.
 *
 * LOBSTER's layout is ask price, ask size, bid price, bid size, repeating outward from the touch.
 * A price of 9999999999 (or its negative) is the vendor's filler for a level that does not exist,
 * and is dropped rather than rendered -- the engine does not invent levels either.
 */
function toLevels(row) {
  const values = row.split(',').map((value) => Number(value));
  const asks = [];
  const bids = [];
  for (let level = 0; level < DEPTH; level++) {
    const askPrice = values[level * 4];
    const askSize = values[level * 4 + 1];
    const bidPrice = values[level * 4 + 2];
    const bidSize = values[level * 4 + 3];
    if (Number.isFinite(askPrice) && Math.abs(askPrice) !== 9999999999 && askSize > 0) {
      asks.push({ priceTicks: askPrice, shares: askSize });
    }
    if (Number.isFinite(bidPrice) && Math.abs(bidPrice) !== 9999999999 && bidSize > 0) {
      bids.push({ priceTicks: bidPrice, shares: bidSize });
    }
  }
  return { asks, bids };
}

/**
 * The scrubber value that lands on this message, or null if none does.
 *
 * The engine resolves a seek to the last message at or before the target, so a usable target is a
 * grid point V with {@code t(seq) <= V < t(seq + 1)}. Messages arrive far faster than the
 * millisecond grid for most of the day, so most seqs have no such point -- which is why the cases
 * are searched for rather than chosen.
 */
function seekTargetFor(openNanos, timestampNanos, nextNanos) {
  const stepsFromOpen = (timestampNanos - openNanos + SCRUB_STEP_NANOS - 1n) / SCRUB_STEP_NANOS;
  const candidate = openNanos + stepsFromOpen * SCRUB_STEP_NANOS;
  return candidate >= timestampNanos && candidate < nextNanos ? candidate : null;
}

async function main() {
  const messagePath = join(DATA_DIR, `${BASENAME}_message_10.csv`);
  const orderbookPath = join(DATA_DIR, `${BASENAME}_orderbook_10.csv`);
  for (const path of [messagePath, orderbookPath]) {
    if (!existsSync(path)) {
      console.error(`missing ${path}\nRun scripts/fetch-data.sh first.`);
      process.exit(1);
    }
  }

  const searchSpan = new Set([OPEN_SEQ, OPEN_SEQ + 1]);
  for (const start of CASE_STARTS) {
    for (let seq = start; seq <= start + SEARCH_WINDOW + 1; seq++) {
      searchSpan.add(seq);
    }
  }
  const messages = await readSelected(messagePath, searchSpan);
  const openNanos = toNanos(messages.get(OPEN_SEQ).split(',')[0]);

  const chosen = [{ seq: OPEN_SEQ, seekTargetNanos: null }];
  for (const start of CASE_STARTS) {
    let found = null;
    for (let seq = start; seq < start + SEARCH_WINDOW; seq++) {
      const timestampNanos = toNanos(messages.get(seq).split(',')[0]);
      const nextNanos = toNanos(messages.get(seq + 1).split(',')[0]);
      const target = seekTargetFor(openNanos, timestampNanos, nextNanos);
      if (target !== null) {
        found = { seq, seekTargetNanos: target };
        break;
      }
    }
    if (found === null) {
      throw new Error(`no scrubber-reachable message within ${SEARCH_WINDOW} of seq ${start}`);
    }
    chosen.push(found);
  }

  const books = await readSelected(orderbookPath, new Set(chosen.map((entry) => entry.seq)));

  const cases = chosen.map(({ seq, seekTargetNanos }) => ({
    seq,
    timestampNanos: toNanos(messages.get(seq).split(',')[0]).toString(),
    seekTargetNanos: seekTargetNanos === null ? null : seekTargetNanos.toString(),
    ...toLevels(books.get(seq)),
  }));

  const golden = {
    $comment:
      'Generated by e2e/scripts/make-golden.mjs from the LOBSTER orderbook file. Top ' +
      `${DEPTH} levels per side after the named message. Prices are ticks of 1/10000 dollar. ` +
      'seekTargetNanos is a value the viewer scrubber can actually take that resolves to that ' +
      'message; null for the session open, which is not seeked to.',
    symbol: SYMBOL,
    sessionDate: SESSION_DATE,
    depth: DEPTH,
    scrubStepNanos: SCRUB_STEP_NANOS.toString(),
    cases,
  };

  const out = join(REPO_ROOT, 'e2e', 'fixtures', 'golden-book.json');
  writeFileSync(out, JSON.stringify(golden, null, 2) + '\n');
  console.log(`wrote ${out} with ${cases.length} cases`);
}

await main();
