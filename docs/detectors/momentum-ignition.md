# Momentum ignition

`DetectorType.MOMENTUM_IGNITION`

## The market structure

Momentum ignition is an attempt to start a move and then sell it to the people who
chase it. The trader buys aggressively enough to move the price and to be visible on
the tape, waits for momentum strategies and stop orders to join, and then liquidates
into the demand they created.

The shape has two halves and both are required:

1. **The ignition** — a burst of aggressive trades in one direction, close together,
   that moves the price by a meaningful number of ticks. Aggressive matters: passive
   fills do not move price, they absorb it.
2. **The liquidation** — aggressive volume back in the _opposite_ direction shortly
   afterwards, of comparable size. This is what separates ignition from an ordinary
   informed move. Someone who buys because they think the price is going up does not
   sell it all back thirty seconds later.

Without the reversal it is just a move. Markets move. The reversal is the evidence
that the mover did not want the position — only the price change.

### Aggressor side

Both halves are defined by the **aggressor**, and LOBSTER's direction column names
the resting order (`docs/data-format.md` §6). The aggressor is the opposite of the
message's `Direction`, which the replay layer has already flipped when it produces a
trade print. The detector reads the aggressor side and never the raw column.

## The rule

1. **Burst.** Within `burstWindowNanos`, aggressive executions on one side totalling
   at least `minBurstShares` across at least `minBurstTrades` separate trades.
2. **Displacement.** The mid moved at least `minMoveHalfTicks` in the direction of
   the burst, measured from the mid before the first trade of the burst to the mid
   after the last.
3. **Reversal.** Within `reversalWindowNanos` of the burst ending, **net** aggressive
   volume back the other way — opposite-side shares minus same-side shares — of at
   least `minReversalFraction` of the burst volume.

The alert spans the first trade of the burst to the last trade of the reversal.

### Why the reversal is net rather than gross

Measured gross, this rule fired 126 times on the sample day, once every three minutes.
Tightening did not help: even a ten-cent move with an 80% reversal left 58. The test
was measuring the wrong quantity. A liquid name trades both ways continuously, so over
any thirty-second window after any burst there are thousands of shares of opposite-side
aggression — that is what a market is, not evidence of anybody exiting.

Netting off same-side aggression makes the quantity mean "the position came back off".
Ordinary churn nets to roughly zero. At unchanged thresholds this alone took 126 alerts
to 32; see [calibration.md](calibration.md).

## Parameters

| Parameter                              | Default | Why                                                                                                                                                                                                                                                                              |
| -------------------------------------- | ------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `momentumIgnition.burstWindowNanos`    | 2 s     | The ignition has to be concentrated to be an ignition. Spread over a minute it is just directional trading.                                                                                                                                                                      |
| `momentumIgnition.minBurstTrades`      | 5       | One large trade that moves price is a block, not an ignition. Several in quick succession is a deliberate push.                                                                                                                                                                  |
| `momentumIgnition.minBurstShares`      | 2,000   | Twenty round lots inside two seconds. On AAPL this is a real push rather than incidental flow; the sample day's mean trade is well under 200 shares.                                                                                                                             |
| `momentumIgnition.minMoveHalfTicks`    | 400     | Two cents of mid movement (`bestBid + bestAsk` undivided, so 400 half-ticks is 2 cents each side). A push that does not move the price by at least a couple of cents has not ignited anything.                                                                                   |
| `momentumIgnition.reversalWindowNanos` | 30 s    | The liquidation has to be close enough to be the same trade idea. Thirty seconds is long enough to unwind into the chasers and short enough that unrelated flow is unlikely to look like a deliberate exit.                                                                      |
| `momentumIgnition.minReversalFraction` | 0.5     | Half the burst volume coming back the other way, **net** of continued aggression in the burst's own direction. Requiring the full amount is too strict — a partial exit at a profit is the normal outcome, and the rest is often worked passively where this rule cannot see it. |
| `momentumIgnition.maxTrackedTrades`    | 4,096   | A bound on the rolling trade window.                                                                                                                                                                                                                                             |

## Known false-positive modes

- **News, and the correction that follows.** A genuine information event produces an
  aggressive burst that moves price; if the initial reaction overshoots and mean-
  reverts within thirty seconds, the shape is identical. This is probably the single
  most common cause here and it is not distinguishable from the tape alone.
- **A large parent order being worked, then a hedge.** An institution buys
  aggressively and then hedges or rebalances in the other direction. Legitimate, and
  the same shape.
- **Two unrelated traders.** With no participant identity, the "burst" and the
  "reversal" need not involve the same actor at all — and on a liquid name they
  usually do not. The rule detects a _market pattern_, not a trader's round trip, and
  cannot claim otherwise.
- **Liquidity vacuum.** A thin book moves several cents on modest volume, so the
  displacement threshold is easier to clear at quiet moments than at busy ones. This
  biases the detector toward the least liquid parts of the session.
- **Hidden executions.** Type-5 prints are real volume that moves no visible level
  (`docs/data-format.md` §9.3). They are counted in the burst volume because they are
  genuine aggression, but they contribute nothing to the displacement test, so a
  burst that is mostly hidden can clear the volume bar and fail the move bar.
