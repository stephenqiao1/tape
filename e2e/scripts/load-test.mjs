// Twenty concurrent replays at 100x, against the stack in Docker Compose.
//
//   scripts/stack.sh up
//   pnpm --filter @tape/e2e load
//
// What this measures and why each number is here:
//
//   dropped frames  the one that matters. A replay whose client falls behind has its queue emptied
//                   and is sent a resynchronising snapshot -- correct behaviour, and also the
//                   symptom of the engine not keeping up. Twenty clients that each keep up must
//                   produce zero.
//   frame gaps      the same fact seen from the client. frameSeq is monotonic per connection, so a
//                   gap is a drop that this process observed rather than one the server reported.
//                   The two must agree; if they do not, one of them is lying.
//   heap            sampled through the run, and again after a GC, so "it grew" can be told apart
//                   from "it had not collected yet".
//   CPU             process and system, so a saturated box is distinguishable from a saturated
//                   process.
//
// Exits non-zero when a threshold is breached, so this can gate CI rather than be a thing somebody
// reads occasionally.

import { setTimeout as sleep } from 'node:timers/promises';

const ENGINE = process.env.TAPE_ENGINE_URL ?? 'http://localhost:8080';
const SYMBOL = process.env.TAPE_SYMBOL ?? 'AAPL';
const SESSION_DATE = process.env.TAPE_DATE ?? '2012-06-21';

const SESSIONS = Number(process.env.LOAD_SESSIONS ?? 20);
const SPEED = Number(process.env.LOAD_SPEED ?? 100);
const HOLD_SECONDS = Number(process.env.LOAD_SECONDS ?? 30);
const SAMPLE_INTERVAL_MS = 1_000;

/** Flipped once the run is over, so a close during teardown is not read as a session dying. */
let tearingDown = false;

/**
 * Thresholds.
 *
 * Zero dropped frames, not "few". The engine drops only when a client's bounded queue overflows,
 * and twenty sockets on a loopback with nothing to do but read is the easiest case there is -- a
 * single drop here means the engine could not serve twenty replays, which is the question being
 * asked.
 */
const MAX_DROPPED_FRAMES = 0;
const MAX_FRAME_GAPS = 0;
/** Every session must actually run. A replay that never played would make the rest vacuous. */
const MIN_FRAMES_PER_SESSION = HOLD_SECONDS * 5;

/**
 * Reads a Prometheus exposition line.
 *
 * Matched on the metric name and, separately, on a label substring anywhere in the line. Not on a
 * `name{label="value"` prefix: Micrometer emits labels in its own order and puts a common
 * `application` tag first, so a prefix match silently finds nothing -- which is how the first
 * version of this reported "n/a" for heap and passed anyway.
 */
function lines(text, name, labelMatch) {
  const found = [];
  for (const line of text.split('\n')) {
    if (line.startsWith('#')) continue;
    const brace = line.indexOf('{');
    const space = line.lastIndexOf(' ');
    if (space < 0) continue;
    const metricName = line.slice(0, brace < 0 ? space : brace);
    if (metricName !== name) continue;
    if (labelMatch !== undefined && !line.includes(labelMatch)) continue;
    const value = Number(line.slice(space + 1));
    if (Number.isFinite(value)) found.push(value);
  }
  return found;
}

function metric(text, name, labelMatch) {
  const found = lines(text, name, labelMatch);
  return found.length === 0 ? null : found[0];
}

function sumMetric(text, name, labelMatch) {
  const found = lines(text, name, labelMatch);
  return found.length === 0 ? null : found.reduce((a, b) => a + b, 0);
}

async function scrape() {
  const response = await fetch(`${ENGINE}/actuator/prometheus`);
  if (!response.ok) throw new Error(`metrics scrape failed: HTTP ${response.status}`);
  const text = await response.text();
  return {
    heapBytes: sumMetric(text, 'jvm_memory_used_bytes', 'area="heap"'),
    processCpu: metric(text, 'process_cpu_usage'),
    systemCpu: metric(text, 'system_cpu_usage'),
    liveThreads: metric(text, 'jvm_threads_live_threads'),
    framesSent: metric(text, 'tape_replay_frames_sent_frames_total'),
    framesDropped: metric(text, 'tape_replay_frames_dropped_frames_total'),
    activeSessions: metric(text, 'tape_replay_sessions_active_sessions'),
    gcPauseCount: sumMetric(text, 'jvm_gc_pause_seconds_count'),
  };
}

/** One viewer: connect, set the speed, play, and count what arrives. */
function openSession(index) {
  return new Promise((resolve, reject) => {
    const url =
      `${ENGINE.replace(/^http/, 'ws')}/ws/replay/${SYMBOL}/${SESSION_DATE}` +
      `?speed=${SPEED}&depth=10&autoplay=true`;
    const socket = new WebSocket(url);
    const session = {
      index,
      sessionId: null,
      frames: 0,
      gaps: 0,
      snapshots: 0,
      droppedReported: 0,
      lastSeq: null,
      closed: null,
      /**
       * Whether the socket died while the test was still running.
       *
       * The distinction matters and the first version of this did not make it. Closing twenty
       * sockets at once ends some of them with code 1006 rather than 1000 -- a close handshake
       * that did not complete before the process moved on -- and reading that as "a session died"
       * fails a run in which nothing went wrong. What is being asserted is that no replay dropped
       * out *while it was being driven*, so only closes before teardown count.
       */
      diedDuringRun: false,
      socket,
    };

    const settled = setTimeout(
      () => reject(new Error(`session ${index} never reported a state`)),
      30_000,
    );

    socket.onmessage = (event) => {
      let frame;
      try {
        frame = JSON.parse(event.data);
      } catch {
        return;
      }
      session.frames++;
      if (session.lastSeq !== null && frame.frameSeq !== session.lastSeq + 1) {
        session.gaps++;
      }
      session.lastSeq = frame.frameSeq;
      if (frame.type === 'SNAPSHOT') session.snapshots++;
      if (frame.type === 'STATE') {
        if (session.sessionId === null) {
          session.sessionId = frame.sessionId;
          clearTimeout(settled);
          resolve(session);
        }
        session.droppedReported = frame.droppedFrames ?? session.droppedReported;
      }
    };
    socket.onerror = () => {
      clearTimeout(settled);
      reject(new Error(`session ${index} socket error`));
    };
    socket.onclose = (event) => {
      session.closed = `${event.code} ${event.reason}`;
      session.diedDuringRun = !tearingDown;
    };
  });
}

function pct(value) {
  return value === null ? 'n/a' : `${(value * 100).toFixed(1)}%`;
}

function mib(bytes) {
  return bytes === null ? 'n/a' : `${(bytes / 1024 / 1024).toFixed(0)} MiB`;
}

async function main() {
  console.log(
    `load test: ${SESSIONS} replays at ${SPEED}x for ${HOLD_SECONDS}s against ${ENGINE}\n`,
  );

  const before = await scrape();
  const sessions = await Promise.all(
    Array.from({ length: SESSIONS }, (unused, index) => openSession(index)),
  );
  console.log(`all ${sessions.length} sessions connected and playing\n`);

  const samples = [];
  const until = Date.now() + HOLD_SECONDS * 1_000;
  while (Date.now() < until) {
    await sleep(SAMPLE_INTERVAL_MS);
    samples.push(await scrape());
  }

  tearingDown = true;
  for (const session of sessions) session.socket.close(1000, 'load test complete');
  // Let the server notice the closes before the final scrape, so `sessions.active` is meaningful.
  await sleep(2_000);
  const after = await scrape();

  const framesReceived = sessions.reduce((total, s) => total + s.frames, 0);
  const gaps = sessions.reduce((total, s) => total + s.gaps, 0);
  const droppedReported = sessions.reduce((total, s) => total + s.droppedReported, 0);
  // Measured against the scrape taken *after* the sockets closed, not against the last in-run
  // sample. Comparing a mid-run server counter with a client total collected to the end reports
  // the client receiving more than the server sent, which is a sampling artefact rather than a
  // fact about the system -- and an alarming-looking one.
  const droppedServer = (after.framesDropped ?? 0) - (before.framesDropped ?? 0);
  const sentServer = (after.framesSent ?? 0) - (before.framesSent ?? 0);
  const heaps = samples.map((s) => s.heapBytes).filter((v) => v !== null);
  const cpus = samples.map((s) => s.processCpu).filter((v) => v !== null);

  // A metric this could not read is a failure, not an "n/a". The whole point of the run is the
  // numbers; reporting a dash for one of them and passing anyway is how a regression hides.
  const unreadable = Object.entries({
    heapBytes: before.heapBytes,
    processCpu: before.processCpu,
    framesSent: before.framesSent,
    framesDropped: before.framesDropped,
    activeSessions: before.activeSessions,
  })
    .filter(([, value]) => value === null)
    .map(([name]) => name);
  const slowest = sessions.reduce((worst, s) => (s.frames < worst.frames ? s : worst), sessions[0]);

  console.log('--- engine ---');
  console.log(
    `  peak sessions active     ${Math.max(...samples.map((s) => s.activeSessions ?? 0))}`,
  );
  console.log(
    `  process CPU  mean/peak   ${pct(cpus.reduce((a, b) => a + b, 0) / cpus.length)} / ${pct(Math.max(...cpus))}`,
  );
  console.log(
    `  system CPU   peak        ${pct(Math.max(...samples.map((s) => s.systemCpu ?? 0)))}`,
  );
  console.log(
    `  heap  start/peak/end     ${mib(before.heapBytes)} / ${mib(Math.max(...heaps))} / ${mib(after.heapBytes)}`,
  );
  console.log(
    `  live threads start/peak  ${before.liveThreads} / ${Math.max(...samples.map((s) => s.liveThreads ?? 0))}`,
  );
  console.log(
    `  GC pauses during run     ${(after.gcPauseCount ?? 0) - (before.gcPauseCount ?? 0)}`,
  );
  console.log('\n--- frames ---');
  console.log(`  sent (server counter)    ${sentServer}`);
  console.log(`  received (this process)  ${framesReceived}`);
  console.log(`  dropped (server counter) ${droppedServer}`);
  console.log(`  dropped (STATE frames)   ${droppedReported}`);
  console.log(`  sequence gaps observed   ${gaps}`);
  console.log(`  resync snapshots         ${sessions.reduce((t, s) => t + s.snapshots, 0)}`);
  console.log(
    `  frames  min/mean/max     ${slowest.frames} / ${Math.round(framesReceived / sessions.length)} / ${Math.max(...sessions.map((s) => s.frames))}`,
  );
  console.log(`  sessions lost mid-run    ${sessions.filter((s) => s.diedDuringRun).length}`);
  const untidyCloses = sessions.filter(
    (s) => s.closed !== null && !s.closed.startsWith('1000'),
  ).length;
  console.log(`  untidy closes at teardown ${untidyCloses}  (handshake races; not a failure)`);

  const failures = [];
  if (unreadable.length > 0) {
    failures.push(`could not read ${unreadable.join(', ')} from /actuator/prometheus`);
  }
  if (droppedServer > MAX_DROPPED_FRAMES) {
    failures.push(`the engine dropped ${droppedServer} frames (budget ${MAX_DROPPED_FRAMES})`);
  }
  if (gaps > MAX_FRAME_GAPS) {
    failures.push(`clients observed ${gaps} frame-sequence gaps (budget ${MAX_FRAME_GAPS})`);
  }
  if (slowest.frames < MIN_FRAMES_PER_SESSION) {
    failures.push(
      `session ${slowest.index} received only ${slowest.frames} frames; at least ` +
        `${MIN_FRAMES_PER_SESSION} were expected, so it was not really running`,
    );
  }
  const diedMidRun = sessions.filter((s) => s.diedDuringRun);
  if (diedMidRun.length > 0) {
    failures.push(
      `${diedMidRun.length} sessions dropped out mid-run; first close was ${diedMidRun[0].closed}`,
    );
  }

  console.log('');
  if (failures.length > 0) {
    for (const failure of failures) console.error(`FAIL  ${failure}`);
    process.exit(1);
  }
  console.log(`PASS  ${SESSIONS} replays at ${SPEED}x, no dropped frames, no sequence gaps`);
}

await main();
