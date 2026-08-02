import { describe, expect, it, vi } from 'vitest';
import { alertPosition, fetchAlerts, type Alert } from './alerts';

/** One alert as `GET /api/alerts/{symbol}/{date}` serves it. */
const LAYERING = {
  id: 7,
  detector: 'layering',
  severity: 'WARNING',
  seqStart: 93244,
  seqEnd: 93309,
  timestampStartNanos: 44_000_000_000_000,
  timestampEndNanos: 44_000_800_000_000,
  summary: '4 bid orders at worsening prices, 180 shares traded against them, 3 of 4 withdrawn',
  evidence: { side: 'BUY', cancelledOrders: 3, cancelledFraction: 0.75 },
};

function respond(body: unknown, status = 200): () => Promise<Response> {
  return () =>
    Promise.resolve(
      new Response(JSON.stringify(body), {
        status,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
}

describe('fetchAlerts', () => {
  it('reads the documented alert shape', async () => {
    const alerts = await fetchAlerts({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl: respond([LAYERING]),
    });

    expect(alerts).toHaveLength(1);
    expect(alerts[0]?.detector).toBe('layering');
    expect(alerts[0]?.severity).toBe('WARNING');
    expect(alerts[0]?.timestampStartNanos).toBe(44_000_000_000_000);
    expect(alerts[0]?.evidence['cancelledFraction']).toBe(0.75);
  });

  it('asks for the session it was given', async () => {
    const fetchImpl = vi.fn(respond([]));

    await fetchAlerts({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl,
    });

    expect(fetchImpl).toHaveBeenCalledWith('http://engine/api/alerts/AAPL/2012-06-21');
  });

  it('skips a detector this build does not know rather than failing', async () => {
    // Forward compatibility: a sixth detector on the server must not stop the viewer rendering
    // the five it understands.
    const alerts = await fetchAlerts({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl: respond([LAYERING, { ...LAYERING, id: 8, detector: 'wash-trading' }]),
    });

    expect(alerts.map((alert) => alert.id)).toEqual([7]);
  });

  it('skips a malformed alert rather than rendering a wrong one', async () => {
    const alerts = await fetchAlerts({
      baseUrl: 'http://engine',
      symbol: 'AAPL',
      sessionDate: '2012-06-21',
      fetchImpl: respond([{ ...LAYERING, id: 9, timestampStartNanos: 'noon' }]),
    });

    expect(alerts).toEqual([]);
  });

  it('reports a failed request rather than pretending there are no alerts', async () => {
    // "The scan found nothing" and "the request failed" are different facts, and a viewer that
    // conflated them would quietly show an empty review queue for a broken endpoint.
    await expect(
      fetchAlerts({
        baseUrl: 'http://engine',
        symbol: 'AAPL',
        sessionDate: '2012-06-21',
        fetchImpl: respond([], 500),
      }),
    ).rejects.toThrow('HTTP 500');
  });
});

describe('alertPosition', () => {
  const at = (timestampStartNanos: number): Alert =>
    ({ ...LAYERING, timestampStartNanos }) as Alert;

  it('places an alert proportionally along the session', () => {
    expect(alertPosition(at(34_200_000_000_000), 34_200_000_000_000, 57_600_000_000_000)).toBe(0);
    expect(alertPosition(at(57_600_000_000_000), 34_200_000_000_000, 57_600_000_000_000)).toBe(1);
    expect(
      alertPosition(at(45_900_000_000_000), 34_200_000_000_000, 57_600_000_000_000),
    ).toBeCloseTo(0.5, 6);
  });

  it('clamps before the session bounds are known', () => {
    // Both ends are zero until the first STATE frame; an unclamped marker would land off the bar.
    expect(alertPosition(at(44_000_000_000_000), 0, 0)).toBe(0);
    expect(alertPosition(at(10), 34_200_000_000_000, 57_600_000_000_000)).toBe(0);
  });
});
