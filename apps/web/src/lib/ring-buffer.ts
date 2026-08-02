/**
 * A fixed-capacity FIFO that overwrites its oldest entry rather than growing.
 *
 * The tape needs a bound that holds under the worst case the protocol permits: 500 prints per
 * TRADES frame at 20 frames a second is 10,000 prints a second, and a replay runs for hours. An
 * array with `push`/`shift` would satisfy the cap but not the cost — `shift` is O(n) and would
 * move 5,000 elements ten thousand times a second. This preallocates once and never allocates
 * again, so a five-minute run at full rate does no work proportional to how long it has been
 * running.
 *
 * `push` returns what it evicted, because a caller mirroring this into a view needs to know
 * which row left, not just that one did.
 */
export class RingBuffer<T> {
  private readonly slots: (T | undefined)[];

  /** Index of the next write. */
  private writeIndex = 0;

  private size = 0;

  constructor(readonly capacity: number) {
    if (!Number.isSafeInteger(capacity) || capacity < 1) {
      throw new RangeError(`capacity must be a positive integer, got ${String(capacity)}`);
    }
    this.slots = new Array<T | undefined>(capacity).fill(undefined);
  }

  get length(): number {
    return this.size;
  }

  /**
   * Appends an item.
   *
   * @returns the evicted item when the buffer was already full, otherwise `undefined`.
   */
  push(item: T): T | undefined {
    const evicted = this.size === this.capacity ? this.slots[this.writeIndex] : undefined;
    this.slots[this.writeIndex] = item;
    this.writeIndex = (this.writeIndex + 1) % this.capacity;
    if (this.size < this.capacity) {
      this.size++;
    }
    return evicted;
  }

  /**
   * The `count` most recently pushed items, newest first.
   *
   * Clamped to what the buffer holds, so asking for more than the capacity is not an error —
   * it is what a caller does after a burst larger than the buffer, and the honest answer is
   * "everything I still have".
   */
  newestFirst(count: number = this.size): T[] {
    const wanted = Math.min(Math.max(Math.trunc(count), 0), this.size);
    const out: T[] = new Array<T>(wanted);
    for (let i = 0; i < wanted; i++) {
      // Walk backwards from the most recent write, wrapping at zero.
      const slot = (this.writeIndex - 1 - i + this.capacity * 2) % this.capacity;
      const item = this.slots[slot];
      if (item === undefined) {
        throw new Error(`ring buffer slot ${String(slot)} is empty inside its own size`);
      }
      out[i] = item;
    }
    return out;
  }

  /** Drops everything. Slots are released so the buffer does not pin evicted objects. */
  clear(): void {
    this.slots.fill(undefined);
    this.writeIndex = 0;
    this.size = 0;
  }
}
