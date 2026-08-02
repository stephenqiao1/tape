import { describe, expect, it } from 'vitest';
import { RingBuffer } from './ring-buffer';

describe('RingBuffer', () => {
  it('reports items newest first', () => {
    const ring = new RingBuffer<number>(5);
    ring.push(1);
    ring.push(2);
    ring.push(3);

    expect(ring.newestFirst()).toEqual([3, 2, 1]);
    expect(ring.length).toBe(3);
  });

  it('returns only the newest items when asked for fewer than it holds', () => {
    const ring = new RingBuffer<number>(5);
    for (const value of [1, 2, 3, 4]) {
      ring.push(value);
    }

    expect(ring.newestFirst(2)).toEqual([4, 3]);
  });

  it('overwrites the oldest item once full and says what it dropped', () => {
    const ring = new RingBuffer<number>(3);
    expect(ring.push(1)).toBeUndefined();
    expect(ring.push(2)).toBeUndefined();
    expect(ring.push(3)).toBeUndefined();

    // A caller mirroring this into a grid needs the evicted row, not just the fact of eviction.
    expect(ring.push(4)).toBe(1);
    expect(ring.newestFirst()).toEqual([4, 3, 2]);
    expect(ring.length).toBe(3);
  });

  it('never exceeds its capacity however much is pushed', () => {
    const ring = new RingBuffer<number>(4);
    for (let i = 0; i < 10_000; i++) {
      ring.push(i);
    }

    expect(ring.length).toBe(4);
    expect(ring.newestFirst()).toEqual([9999, 9998, 9997, 9996]);
  });

  it('stays correct across many wraps', () => {
    // The index arithmetic wraps twice per capacity; a sign error shows up here and nowhere else.
    const ring = new RingBuffer<number>(3);
    for (let i = 0; i < 7; i++) {
      ring.push(i);
    }

    expect(ring.newestFirst()).toEqual([6, 5, 4]);
  });

  it('clamps a request larger than it holds instead of failing', () => {
    const ring = new RingBuffer<number>(5);
    ring.push(1);

    expect(ring.newestFirst(100)).toEqual([1]);
  });

  it('is empty after clearing', () => {
    const ring = new RingBuffer<number>(3);
    ring.push(1);
    ring.push(2);

    ring.clear();

    expect(ring.length).toBe(0);
    expect(ring.newestFirst()).toEqual([]);
  });

  it('refuses a capacity that is not a positive integer', () => {
    expect(() => new RingBuffer<number>(0)).toThrow(RangeError);
    expect(() => new RingBuffer<number>(-1)).toThrow(RangeError);
    expect(() => new RingBuffer<number>(1.5)).toThrow(RangeError);
  });
});
