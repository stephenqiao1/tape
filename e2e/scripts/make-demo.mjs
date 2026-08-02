#!/usr/bin/env node
/**
 * Records the walkthrough against the running stack and produces the committed media.
 *
 *   scripts/stack.sh up
 *   pnpm demo
 *
 * Two artefacts, because they answer different questions:
 *
 *   docs/media/tape-demo.mp4   the full walkthrough, for someone who has decided to watch
 *   docs/media/tape-demo.gif   a short silent loop, for the top of the README
 *
 * The GIF is a *clip* of the same recording, not a second take. A README GIF that shows something
 * the video does not would be a small lie told twice a day forever.
 *
 * Requires ffmpeg. It is not a project dependency and is not installed by this script: adding a
 * media toolchain to a market-data repository so that a README can have a picture is the wrong
 * trade, and the two committed files mean nobody needs ffmpeg to *read* the README.
 */

import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, rmSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const E2E = join(HERE, '..');
const REPO = join(E2E, '..');
const MEDIA = join(REPO, 'docs', 'media');
const OUTPUT = join(E2E, 'demo', 'output');

/**
 * The window of the recording the GIF is cut from, in seconds.
 *
 * The alert click and the pattern replaying after it -- the part that shows what the tool is for.
 * Override with DEMO_GIF_START / DEMO_GIF_SECONDS after watching the mp4, since the exact offset
 * moves whenever the storyboard does.
 */
const GIF_START = process.env.DEMO_GIF_START ?? '52';
const GIF_SECONDS = process.env.DEMO_GIF_SECONDS ?? '20';

/** Wide enough to read the ladder on a laptop, small enough to be a README asset. */
const GIF_WIDTH = process.env.DEMO_GIF_WIDTH ?? '900';
const GIF_FPS = process.env.DEMO_GIF_FPS ?? '10';

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { stdio: 'inherit', ...options });
  if (result.error) {
    throw result.error;
  }
  if (result.status !== 0) {
    throw new Error(`${command} exited ${String(result.status)}`);
  }
}

function requireFfmpeg() {
  const probe = spawnSync('ffmpeg', ['-version'], { stdio: 'ignore' });
  if (probe.status !== 0) {
    console.error(
      'ffmpeg is not on PATH.\n' +
        '  macOS:  brew install ffmpeg\n' +
        '  Debian: sudo apt-get install ffmpeg\n\n' +
        'The committed media in docs/media/ is what the README uses; ffmpeg is only needed to\n' +
        'regenerate it.',
    );
    process.exit(1);
  }
}

/** The newest .webm Playwright wrote. It names them by hash, so it cannot be predicted. */
function newestRecording() {
  const found = [];
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const path = join(dir, entry.name);
      if (entry.isDirectory()) {
        walk(path);
      } else if (entry.name.endsWith('.webm')) {
        found.push({ path, mtime: statSync(path).mtimeMs });
      }
    }
  };
  if (!existsSync(OUTPUT)) {
    throw new Error(`no recording under ${OUTPUT}`);
  }
  walk(OUTPUT);
  if (found.length === 0) {
    throw new Error(`no .webm under ${OUTPUT}; did the recording fail?`);
  }
  found.sort((a, b) => b.mtime - a.mtime);
  return found[0].path;
}

function duration(path) {
  const out = execFileSync('ffprobe', [
    '-v',
    'error',
    '-show_entries',
    'format=duration',
    '-of',
    'default=noprint_wrappers=1:nokey=1',
    path,
  ]);
  return Number(out.toString().trim());
}

requireFfmpeg();

// A stale recording silently becoming the new demo is the one failure mode here worth designing
// against, so the directory starts empty every time.
rmSync(OUTPUT, { recursive: true, force: true });
mkdirSync(MEDIA, { recursive: true });

console.log('==> recording the walkthrough (this takes about a minute of wall clock)');
run('pnpm', ['exec', 'playwright', 'test', '--config', 'demo/demo.config.ts'], { cwd: E2E });

const webm = newestRecording();
const seconds = duration(webm);
console.log(`==> recorded ${webm} (${seconds.toFixed(1)}s)`);

const mp4 = join(MEDIA, 'tape-demo.mp4');
const gif = join(MEDIA, 'tape-demo.gif');

// H.264 + faststart: plays inline on GitHub and in every browser, and the moov atom up front means
// it starts without downloading the whole file.
console.log('==> writing the mp4');
run('ffmpeg', [
  '-y',
  '-i',
  webm,
  '-c:v',
  'libx264',
  '-preset',
  'slow',
  '-crf',
  '26',
  '-pix_fmt',
  'yuv420p',
  '-movflags',
  '+faststart',
  '-an',
  mp4,
]);

if (Number(GIF_START) + Number(GIF_SECONDS) > seconds) {
  console.error(
    `the GIF window (${GIF_START}s + ${GIF_SECONDS}s) runs past the ${seconds.toFixed(1)}s ` +
      'recording. Set DEMO_GIF_START / DEMO_GIF_SECONDS.',
  );
  process.exit(1);
}

// Two passes with a generated palette. A GIF is 256 colours; letting ffmpeg pick them from this
// clip rather than from a fixed web palette is the difference between a readable ladder and a
// dithered mess, and it costs one extra pass.
console.log(
  `==> writing the gif (${GIF_START}s .. ${String(Number(GIF_START) + Number(GIF_SECONDS))}s)`,
);
const filters =
  `fps=${GIF_FPS},scale=${GIF_WIDTH}:-1:flags=lanczos,` +
  'split[a][b];[a]palettegen=max_colors=192:stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=4:diff_mode=rectangle';
run('ffmpeg', [
  '-y',
  '-ss',
  GIF_START,
  '-t',
  GIF_SECONDS,
  '-i',
  webm,
  '-filter_complex',
  filters,
  '-loop',
  '0',
  gif,
]);

const sizeMb = (path) => (statSync(path).size / 1024 / 1024).toFixed(1);
console.log(`\n  ${mp4}  ${sizeMb(mp4)} MB`);
console.log(`  ${gif}  ${sizeMb(gif)} MB`);
if (statSync(gif).size > 8 * 1024 * 1024) {
  console.warn(
    '\n  the gif is over 8 MB -- lower DEMO_GIF_FPS or DEMO_GIF_WIDTH before committing',
  );
}
