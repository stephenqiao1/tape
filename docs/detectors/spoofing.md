# Spoofing

`DetectorType.SPOOFING`

## The market structure

Spoofing is layering compressed to a single order and a much shorter clock. A large
order is placed close enough to the touch to be seen and believed, held just long
enough for the market to react to it, and cancelled before it can trade.

What makes it spoofing rather than a cancelled order is the **combination of size,
proximity, brevity and effect**:

- **Size** — it has to be big enough to move someone's mind. A 100-share bid changes
  nothing.
- **Proximity** — depth ten levels down is not read as pressure. Spoofs sit at or
  near the touch.
- **Brevity** — it must not trade, so it is cancelled in milliseconds. A genuine
  order that large would expect to be filled.
- **Effect** — the price moved _toward_ the order while it rested. This is the part
  that distinguishes a spoof from a large order the trader thought better of, and it
  is the reason this detector is far more specific than a simple "big fast cancel"
  rule.

### "Toward it"

For a **bid** spoof, the intent is to make the market look bid, so buyers lift and
the price rises. "Toward" therefore means **up**: the mid rose between placement and
cancellation. For an **ask** spoof, down.

Mid is used rather than the touch on the spoof's own side because the spoof order
_is_ the touch on its own side once placed — measuring the effect using a number the
spoof itself sets would be circular. The opposite side moving is the market
responding.

Mid is held in half-ticks (`bestBid + bestAsk`, undivided) so no rounding is
introduced; the threshold is expressed in the same units.

## The rule

All five, for one order:

1. **New limit order** for at least `minShares`, and at least `sizeMultipleOfLevel`
   times the displayed size already at the touch on its side. The multiple is what
   makes this scale-free — "large" on a 200-share touch is not "large" on a
   20,000-share one.
2. **Within `nearTouchTicks`** of the best price on its own side at placement.
3. **Cancelled or deleted** — never executed — within `maxLifetimeNanos`.
4. **The mid moved at least `minMidMoveHalfTicks`** in the favourable direction
   between placement and cancellation.
5. **The order never traded.** A partial fill means it was real liquidity.
6. **It was not replaced.** No comparable order — at least `replacementSharesFraction` of its size,
   within `replacementTicks` of its price, on the same side — appears within
   `replacementWindowNanos`. See below.

The alert spans placement to cancellation, and is emitted one `replacementWindowNanos` later —
alerts therefore arrive up to a second late, which for a review queue is nothing.

## Parameters

| Parameter                            | Default | Why                                                                                                                                                                                                                                                                                                                                               |
| ------------------------------------ | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `spoofing.minShares`                 | 500     | Five round lots. Below this the order is not conspicuous on a name like AAPL and no one reprices against it.                                                                                                                                                                                                                                      |
| `spoofing.sizeMultipleOfLevel`       | 3       | Three times the size already resting at the touch is an order that visibly changes the shape of the book. Two catches ordinary size variation; five misses real spoofs on a thin touch.                                                                                                                                                           |
| `spoofing.nearTouchTicks`            | 500     | Five cents in 1/10000-dollar ticks (`docs/data-format.md` §5). On a $585 stock trading in penny increments, five cents is "at the touch" for practical purposes; ten levels of AAPL depth typically spans less than that.                                                                                                                         |
| `spoofing.maxLifetimeNanos`          | 500 ms  | The brief in the task is "milliseconds". Half a second is generous — genuine orders that large usually live seconds or minutes — and tightening to 100 ms cuts real spoofs that waited for a reaction.                                                                                                                                            |
| `spoofing.replacementWindowNanos`    | 1 s     | **Added after the first scan**, where cancel-replace was the single largest source of alerts — one 500-share bid stepping 585.14, 585.15, 585.18, 585.19 produced four "spoofs" describing one ordinary reprice. A second is long enough to catch a reprice and short enough not to swallow a genuine spoof followed later by unrelated interest. |
| `spoofing.replacementSharesFraction` | 0.5     | Half the size still reads as the same intent moved. Requiring the identical size misses a reprice that also trims.                                                                                                                                                                                                                                |
| `spoofing.replacementTicks`          | 500     | Five cents, the same neighbourhood as `nearTouchTicks`. A reprice steps; it does not jump.                                                                                                                                                                                                                                                        |
| `spoofing.minMidMoveHalfTicks`       | 100     | Half a cent of mid movement (100 half-ticks = 1 cent of combined bid+ask). Requiring a full cent of mid move demands the market visibly reprice; anything less is noise on a fast-moving name.                                                                                                                                                    |

## Known false-positive modes

- **Fleeting quotes.** A large fraction of all modern order flow is placed and
  cancelled within milliseconds as a matter of ordinary strategy — latency arbitrage,
  quote maintenance, hedging against a moving reference price. Most of it is not
  spoofing. The mid-move requirement is what keeps this from firing on all of it, but
  a fleeting quote placed just as the market happened to move will still qualify.
- **Reverse causation.** The rule requires the price to move toward the order but
  cannot establish that the order _caused_ it. An informed trader who bids
  aggressively because they expect the price to rise, then pulls when they get
  filled elsewhere, produces exactly this shape — and the price moved for the reason
  they anticipated, not because of their order.
- **Cancel-and-replace.** This was the dominant false positive on the sample day —
  a 500-share bid stepping 585.14, 585.15, 585.18, 585.19 produced four "spoofs"
  describing one ordinary reprice. It is now suppressed by the replacement test, which
  took the count from 138 to 26. Not eliminated: a reprice landing outside
  `replacementTicks`, or arriving later than `replacementWindowNanos`, still qualifies.
- **Iceberg / reserve orders.** The visible slice of a large hidden order is
  replaced repeatedly, and each replacement is a place-and-cancel near the touch.
- **Windowed feed.** `nearTouchTicks` is measured against the best price the
  reconstructed book knows about. That is exact for the top nine levels of a level-10
  extract (`docs/data-format.md` §10), so this particular risk is small here — but a
  shallower extract would make "near the touch" mean less.
- **The mid can move for one tick's worth of unrelated reasons.** On a quiet book a
  single small order on the other side moves the mid. The half-tick threshold is set
  above the smallest possible move for exactly this reason, but a thin book at a
  quiet moment remains the weakest case.
