# Layering

`DetectorType.LAYERING`

## The market structure

Layering is the oldest book-based manipulation and the easiest to describe:

1. The layerer stacks several orders on **one side** of the book at successively
   worse prices — a wall of bids below the touch, say. None of them are meant to
   trade. Their job is to make the bid side look deep, so anyone reading displayed
   depth concludes there is buying interest.
2. Having created that impression, the layerer trades in the **opposite** direction
   — sells into the market their own wall made look strong.
3. The wall is then cancelled, because it was never real liquidity and holding it
   risks being filled.

The signature is the sequence, not any one part. Stacking bids is normal. Selling is
normal. Cancelling is normal — most orders are cancelled. What is not normal is
**stack, trade against the stack's implication, unstack**, all inside a few seconds.

### Which side trades

This is the part that is easy to get backwards, and LOBSTER's direction column makes
it worse (`docs/data-format.md` §6).

The layered orders are on side **S**. The aggressive trade must come from the side
_opposite_ S — the layerer sells into the bids they inflated. In LOBSTER, an
execution's `Direction` names the **resting** order, and the aggressor is the other
side. So a sell-initiated trade is an execution against a **resting bid**, whose
`Direction` is `1` (buy).

Which means: **the qualifying execution carries the same side value as the layered
orders.** A bid wall is followed by executions with `Direction = 1`. Reading that
column as the aggressor would invert the rule and it would never fire on real
layering — only on the opposite, harmless shape.

## The rule

A layering alert requires all four, in order:

1. **A stack.** At least `minOrders` new limit orders totalling at least `minStackShares`, on one
   side, all placed within `placementWindow`, at **strictly successively worse** prices — each further from
   the touch than the last. Monotonicity is what distinguishes a deliberate ladder
   from ordinary quoting activity that happens to land on several levels.
2. **Still resting.** The stacked orders are live when the trade arrives. A ladder
   that was already half-filled is a ladder that was trading, which is the opposite
   of the claim.
3. **The trade.** An execution against resting orders on the stacked side, within
   `tradeWindow` of the last placement, for at least `minTradeShares`.
4. **The unstack.** At least `minCancelledFraction` of the stacked orders are
   cancelled or deleted within `cancelWindow` of that trade.

The alert spans from the first placement to the last cancellation.

## Parameters

| Parameter                          | Default | Why                                                                                                                                                                                                                                                                                                                                                                                             |
| ---------------------------------- | ------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `layering.minStackShares`          | 300     | **Added after the first scan.** Without it the rule flagged ladders of four 18-share bids — one algorithm, certainly, but 72 shares on AAPL creates no false impression of depth, and that impression is the whole theory of the offence. 300 shares across the stack is comparable to a real level on this book. Nothing above 500 exists in the sample; see [calibration.md](calibration.md). |
| `layering.minOrders`               | 4       | Three is a coincidence; a market maker quoting three levels is doing its job. Four consecutive worse-priced orders inside a second is a deliberate shape. Raising this to 5 roughly halves the count on the sample and starts missing short ladders.                                                                                                                                            |
| `layering.placementWindowNanos`    | 2 s     | A ladder built by one actor goes in fast. Two seconds is loose enough to survive an algo pacing its own orders and tight enough to exclude a level being added every few seconds over a minute, which is ordinary quoting.                                                                                                                                                                      |
| `layering.tradeWindowNanos`        | 3 s     | The trade is the point of the exercise and follows promptly. Beyond a few seconds the causal story weakens badly — the book has moved on and the wall is no longer what the trade is reacting to.                                                                                                                                                                                               |
| `layering.cancelWindowNanos`       | 3 s     | Symmetric with the trade window. The wall comes down once it has done its job.                                                                                                                                                                                                                                                                                                                  |
| `layering.minCancelledFraction`    | 0.75    | Requiring _all_ of them is brittle: one order of the four may be genuinely filled or partially cancelled first. Three of four is the smallest fraction that still means "the ladder was withdrawn" rather than "some of it aged out".                                                                                                                                                           |
| `layering.minTradeShares`          | 100     | One round lot. Below that the "aggressive trade" is noise and the pattern is a coincidence of timing.                                                                                                                                                                                                                                                                                           |
| `layering.maxTrackedOrdersPerSide` | 512     | A bound, not a threshold. See below.                                                                                                                                                                                                                                                                                                                                                            |

### Bounding

The detector holds live placements per side so it can test monotonicity and later
cancellation. That structure is capped at `maxTrackedOrdersPerSide` and evicts
oldest-first, and entries older than `placementWindow + tradeWindow + cancelWindow`
can never contribute to an alert and are dropped on arrival of any later message. A
full trading day is 400,000 messages and an uncapped map keyed on order id would
grow all day for no benefit.

## Known false-positive modes

- **Market maker ladder repricing.** A market maker quoting five levels a side
  reprices the whole ladder when the touch moves: cancel five, place five, one tick
  over. If a trade lands in the middle of that cycle the shape is indistinguishable
  from layering. This is the dominant false positive and there is no way to separate
  it without participant attribution.
- **Iceberg replenishment.** A large resting order that replenishes in visible
  slices produces repeated place/cancel at nearby prices around trades.
- **The wall is real and gets pulled on news.** Genuine resting interest cancelled
  because the market moved is legitimate risk management, and looks identical.
- **Coincidental composition.** With no participant id, the "stack" may be four
  different traders who each placed one order, and the "unstack" four unrelated
  cancellations. On a liquid name at a busy moment this happens by chance. The
  monotonic-price requirement suppresses most of it, but not all.
- **Windowed-feed artefacts.** A level-10 extract loses orders that leave the
  window. An order that appears cancelled may simply have fallen out of view. The
  detector reads cancels from the message stream rather than from book removal,
  which avoids the worst of this, but the stream itself is windowed.

The honest summary: this rule finds _ladders adjacent to trades_. Deciding whether a
given one was manipulation needs the attributed flow this data does not have, which
is why the alert carries every order id and lets a reviewer watch it.
