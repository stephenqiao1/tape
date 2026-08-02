import { describe, expect, it } from 'vitest';
import { parseFrame } from './protocol';
import {
  ALERT_JSON,
  DELTA_JSON,
  SNAPSHOT_JSON,
  STATE_JSON,
  TRADES_JSON,
} from './__fixtures__/protocol-frames';

/**
 * The client's half of the wire contract, against the document's own examples.
 *
 * If `docs/protocol.md` changes and this does not, one of them is wrong — which is the point.
 */
describe('parseFrame', () => {
  it('reads the documented SNAPSHOT frame', () => {
    const result = parseFrame(SNAPSHOT_JSON);

    expect(result.kind).toBe('frame');
    if (result.kind !== 'frame' || result.frame.type !== 'SNAPSHOT') {
      throw new Error('expected a SNAPSHOT frame');
    }
    expect(result.frame.frameSeq).toBe(1);
    expect(result.frame.sessionTimestampNanos).toBe(34_200_000_000_000);
    expect(result.frame.seq).toBe(1);
    expect(result.frame.depth).toBe(2);
    expect(result.frame.bids).toEqual([
      { priceTicks: 5_853_300, shares: 100 },
      { priceTicks: 5_853_200, shares: 300 },
    ]);
    expect(result.frame.asks).toEqual([{ priceTicks: 5_853_400, shares: 200 }]);
  });

  it('reads the documented DELTA frame', () => {
    const result = parseFrame(DELTA_JSON);

    if (result.kind !== 'frame' || result.frame.type !== 'DELTA') {
      throw new Error('expected a DELTA frame');
    }
    expect(result.frame.seq).toBe(4812);
    expect(result.frame.messages).toBe(1204);
    expect(result.frame.changes).toEqual([
      { side: 'BUY', priceTicks: 5_853_300, shares: 500 },
      { side: 'SELL', priceTicks: 5_853_400, shares: 0 },
    ]);
  });

  it('reads the documented TRADES frame, keeping each print its own timestamp', () => {
    const result = parseFrame(TRADES_JSON);

    if (result.kind !== 'frame' || result.frame.type !== 'TRADES') {
      throw new Error('expected a TRADES frame');
    }
    expect(result.frame.omitted).toBe(0);
    expect(result.frame.trades).toHaveLength(2);
    const [first, second] = result.frame.trades;
    // The frame's own timestamp is 34200500000000; the prints are earlier and differ from it
    // and from each other, which is the property a tape depends on.
    expect(first?.timestampNanos).toBe(34_200_499_000_000);
    expect(second?.timestampNanos).toBe(34_200_499_500_000);
    expect(first?.aggressorSide).toBe('SELL');
    expect(second?.hidden).toBe(true);
  });

  it('reads the documented ALERT frame, which nothing emits yet', () => {
    const result = parseFrame(ALERT_JSON);

    if (result.kind !== 'frame' || result.frame.type !== 'ALERT') {
      throw new Error('expected an ALERT frame');
    }
    expect(result.frame.rule).toBe('quote-stuffing');
    expect(result.frame.severity).toBe('WARNING');
    expect(result.frame.summary).toBe('412 messages in 50 ms');
  });

  it('reads the documented STATE frame', () => {
    const result = parseFrame(STATE_JSON);

    if (result.kind !== 'frame' || result.frame.type !== 'STATE') {
      throw new Error('expected a STATE frame');
    }
    expect(result.frame.sessionId).toBe('8f14e45f-ea8f-4b47-9b2a-1c0f5d7e3a21');
    expect(result.frame.symbol).toBe('AAPL');
    expect(result.frame.sessionDate).toBe('2012-06-21');
    expect(result.frame.state).toBe('PLAYING');
    expect(result.frame.speed).toBe(10);
    expect(result.frame.messagesPerSecond).toBe(1000);
    expect(result.frame.lagging).toBe(false);
    expect(result.frame.tickIntervalNanos).toBe(50_000_000);
    expect(result.frame.depth).toBe(10);
  });

  it('keeps a late-session nanosecond timestamp exact', () => {
    // 57,599,999,999,999 ns is the far end of a trading day and well inside the safe integer
    // range. A client that reached for a float here would move the last trade of the day.
    const raw = STATE_JSON.replace(
      '"positionNanos": 34201000000000',
      '"positionNanos": 57599999999999',
    );
    const result = parseFrame(raw);

    if (result.kind !== 'frame' || result.frame.type !== 'STATE') {
      throw new Error('expected a STATE frame');
    }
    expect(result.frame.positionNanos).toBe(57_599_999_999_999);
  });

  it('ignores a frame type it does not recognise rather than failing', () => {
    // Forward compatibility is a protocol requirement: a sixth frame type must not stop an
    // older client rendering the five it understands.
    const result = parseFrame(
      '{"type":"IMBALANCE","frameSeq":9,"sessionTimestampNanos":1,"paired":500}',
    );

    expect(result).toEqual({ kind: 'ignored', frameType: 'IMBALANCE' });
  });

  it.each([
    ['not JSON at all', 'not json'],
    ['a JSON array', '[]'],
    ['no type', '{"frameSeq":1}'],
    ['a missing envelope field', '{"type":"DELTA","frameSeq":1,"seq":2,"messages":3,"changes":[]}'],
    [
      'a side that is not a side',
      '{"type":"DELTA","frameSeq":1,"sessionTimestampNanos":1,"seq":2,"messages":3,"changes":[{"side":"MAYBE","priceTicks":1,"shares":1}]}',
    ],
    [
      'a price that is a string',
      '{"type":"SNAPSHOT","frameSeq":1,"sessionTimestampNanos":1,"seq":1,"depth":1,"bids":[{"priceTicks":"5853300","shares":1}],"asks":[]}',
    ],
    [
      'a fractional share count',
      '{"type":"SNAPSHOT","frameSeq":1,"sessionTimestampNanos":1,"seq":1,"depth":1,"bids":[{"priceTicks":1,"shares":1.5}],"asks":[]}',
    ],
  ])('reports %s as malformed rather than throwing', (_label, raw) => {
    const result = parseFrame(raw);

    expect(result.kind).toBe('malformed');
    if (result.kind === 'malformed') {
      expect(result.reason.length).toBeGreaterThan(0);
    }
  });

  it('accepts a snapshot with both sides empty', () => {
    // An empty side is written as `[]` rather than omitted, so "no bids" stays distinguishable
    // from "the field is missing" — and the second of those is malformed.
    const result = parseFrame(
      '{"type":"SNAPSHOT","frameSeq":1,"sessionTimestampNanos":1,"seq":1,"depth":10,"bids":[],"asks":[]}',
    );

    if (result.kind !== 'frame' || result.frame.type !== 'SNAPSHOT') {
      throw new Error('expected a SNAPSHOT frame');
    }
    expect(result.frame.bids).toEqual([]);
    expect(result.frame.asks).toEqual([]);
  });
});
