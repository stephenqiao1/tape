/**
 * Display formatting for the values the protocol carries.
 *
 * Everything here is integer arithmetic. A price is ticks of 1/10000 of a dollar, and dividing
 * one by 10000 to format it would put a binary float in the middle of a price path for no
 * reason — `5853300 / 10000` is not exactly `585.33`, and the repository's whole position on
 * prices (`AGENTS.md` §4) is that they do not become floats.
 */

/** Ticks per dollar. LOBSTER prices are integers in units of 1/10000 of a dollar. */
const TICKS_PER_DOLLAR = 10_000;

const NANOS_PER_MILLI = 1_000_000;
const MILLIS_PER_SECOND = 1_000;
const SECONDS_PER_MINUTE = 60;
const MINUTES_PER_HOUR = 60;

function pad(value: number, width: number): string {
  return value.toString().padStart(width, '0');
}

/**
 * A price in ticks as a decimal string, e.g. `5853300` → `585.33`.
 *
 * Trailing sub-cent digits are kept only when they carry information: LOBSTER quotes whole
 * cents almost everywhere, and rendering `585.3300` on every row would be noise. A price with a
 * real sub-cent component still shows all four digits rather than being rounded away.
 */
export function formatPrice(priceTicks: number): string {
  const negative = priceTicks < 0;
  const abs = Math.abs(priceTicks);
  const whole = Math.trunc(abs / TICKS_PER_DOLLAR);
  const fraction = abs % TICKS_PER_DOLLAR;
  const digits = pad(fraction, 4);
  // Sub-cent digits are the last two; drop them only when both are zero.
  const trimmed = digits.endsWith('00') ? digits.slice(0, 2) : digits;
  return `${negative ? '-' : ''}${whole.toString()}.${trimmed}`;
}

/**
 * Nanoseconds after midnight as `HH:MM:SS.mmm`.
 *
 * Milliseconds are the requested resolution and also about the finest a person can read off a
 * moving clock. The underlying value keeps its full nanosecond precision; only the display is
 * truncated, and it truncates rather than rounds so the clock never shows a time the replay has
 * not reached.
 */
export function formatSessionTime(timestampNanos: number): string {
  if (!Number.isFinite(timestampNanos) || timestampNanos < 0) {
    return '--:--:--.---';
  }
  const totalMillis = Math.trunc(timestampNanos / NANOS_PER_MILLI);
  const millis = totalMillis % MILLIS_PER_SECOND;
  const totalSeconds = Math.trunc(totalMillis / MILLIS_PER_SECOND);
  const seconds = totalSeconds % SECONDS_PER_MINUTE;
  const totalMinutes = Math.trunc(totalSeconds / SECONDS_PER_MINUTE);
  const minutes = totalMinutes % MINUTES_PER_HOUR;
  const hours = Math.trunc(totalMinutes / MINUTES_PER_HOUR);
  return `${pad(hours, 2)}:${pad(minutes, 2)}:${pad(seconds, 2)}.${pad(millis, 3)}`;
}

/** A share count with thousands separators. Locale-independent so tests do not move with a machine. */
export function formatShares(shares: number): string {
  const negative = shares < 0;
  const digits = Math.abs(Math.trunc(shares)).toString();
  let grouped = '';
  for (let i = 0; i < digits.length; i++) {
    if (i > 0 && (digits.length - i) % 3 === 0) {
      grouped += ',';
    }
    // charAt, not an index: `noUncheckedIndexedAccess` types `digits[i]` as possibly undefined,
    // and concatenating that would put "undefined" in a share count rather than fail.
    grouped += digits.charAt(i);
  }
  return `${negative ? '-' : ''}${grouped}`;
}

/**
 * A playback rate, e.g. `1000` → `1000x`, `0.5` → `0.5x`.
 *
 * Speed is the protocol's only non-integer, so this is the only formatter here that touches a
 * float at all.
 */
export function formatSpeed(speed: number): string {
  if (!Number.isFinite(speed)) {
    return '—';
  }
  // `String` rather than `toFixed`: a speed selector offering "0.10x" and "25.50x" reads like a
  // currency, and the trailing zeros carry no information a rate needs.
  return `${String(Math.round(speed * 100) / 100)}x`;
}
