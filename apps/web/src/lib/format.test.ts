import { describe, expect, it } from 'vitest';
import { formatPrice, formatSessionTime, formatShares, formatSpeed } from './format';

describe('formatPrice', () => {
  it('renders whole-cent prices with two decimals', () => {
    // 5853300 ticks of 1/10000 of a dollar is $585.33 — the AAPL price the protocol document uses.
    expect(formatPrice(5_853_300)).toBe('585.33');
  });

  it('keeps sub-cent digits when a price actually has them', () => {
    expect(formatPrice(5_853_350)).toBe('585.3350');
    expect(formatPrice(5_853_301)).toBe('585.3301');
  });

  it('pads a fraction below ten cents', () => {
    expect(formatPrice(5_850_500)).toBe('585.05');
    expect(formatPrice(10_000)).toBe('1.00');
  });

  it('handles zero and negatives', () => {
    expect(formatPrice(0)).toBe('0.00');
    expect(formatPrice(-5_853_300)).toBe('-585.33');
  });

  it('is exact where dividing by ten thousand would not be', () => {
    // 0.1 + 0.2 arithmetic has no place on a price ladder. Integer division and a string join
    // give the same answer on every machine, forever.
    expect(formatPrice(1_112_223)).toBe('111.2223');
  });
});

describe('formatSessionTime', () => {
  it('renders nanoseconds after midnight as a clock to the millisecond', () => {
    // 34,200,000,000,000 ns is 09:30:00.000 — the opening bell, and where the sample starts.
    expect(formatSessionTime(34_200_000_000_000)).toBe('09:30:00.000');
  });

  it('renders the far end of a session', () => {
    expect(formatSessionTime(57_600_000_000_000)).toBe('16:00:00.000');
  });

  it('truncates rather than rounds', () => {
    // A clock that rounded up would briefly show a time the replay had not reached.
    expect(formatSessionTime(34_200_000_999_999)).toBe('09:30:00.000');
    expect(formatSessionTime(34_200_001_000_000)).toBe('09:30:00.001');
  });

  it('pads every component', () => {
    expect(formatSessionTime(3_661_007_000_000)).toBe('01:01:01.007');
  });

  it('shows placeholders for a value that is not a time', () => {
    expect(formatSessionTime(-1)).toBe('--:--:--.---');
    expect(formatSessionTime(Number.NaN)).toBe('--:--:--.---');
  });
});

describe('formatShares', () => {
  it('groups thousands', () => {
    expect(formatShares(0)).toBe('0');
    expect(formatShares(100)).toBe('100');
    expect(formatShares(1_000)).toBe('1,000');
    expect(formatShares(1_234_567)).toBe('1,234,567');
  });

  it('groups negatives too', () => {
    expect(formatShares(-1_234)).toBe('-1,234');
  });
});

describe('formatSpeed', () => {
  it('renders whole and fractional rates', () => {
    expect(formatSpeed(1)).toBe('1x');
    expect(formatSpeed(1000)).toBe('1000x');
    expect(formatSpeed(0.1)).toBe('0.1x');
    expect(formatSpeed(25.5)).toBe('25.5x');
  });
});
