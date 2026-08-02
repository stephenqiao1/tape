# Marking the close

`DetectorType.MARKING_THE_CLOSE`

## The market structure

The closing price is the most consequential number a stock prints all day. It marks
portfolios, settles derivatives, sets index weights, and determines fund NAVs.
Anyone holding a position whose value is struck at the close has an incentive to push
that print, and the cheapest way to do it is to trade aggressively and one-sidedly in
the final minutes, when there is less time for the market to absorb it.

The signature is **disproportionate, directional aggression at the close**, measured
against what that same session did all day. Two parts:

- **Disproportion** — closing-minute aggressive volume far above the session's own
  per-minute baseline. Absolute volume is useless as a test because closing volume is
  structurally enormous on every stock, every day.
- **Direction** — the volume is one-sided. Ordinary closing volume is huge but
  roughly two-sided, because it is dominated by index funds and closing auctions
  crossing buyers against sellers. A push is not two-sided; that is the whole point.

Both are needed. Volume alone flags every stock every day.

## The baseline

The comparison is intra-session and self-normalising: the mean aggressive shares per
minute over the session **excluding** the closing window. Using the session's own
earlier activity rather than a historical average means the rule needs no reference
data, works on the first day a symbol is loaded, and adapts automatically to a quiet
name or a frantic one.

The exclusion matters. Including the closing window in its own baseline would drag
the baseline up by precisely the amount being tested and blunt the rule.

## The rule

Evaluated **once per session, at the end**, per aggressor side:

1. **The closing window** is the final `closingWindowNanos` of the session, where
   "the session" ends at the last message's timestamp rather than at a wall-clock
   time — the data defines its own close.
2. **Baseline** = aggressive shares per minute before that window. If the session is
   shorter than `minBaselineNanos` there is no meaningful baseline and nothing fires.
3. **Disproportion**: closing-window aggressive shares per minute at least
   `volumeMultiple` times the baseline.
4. **Direction**: the one-sided imbalance in the window,
   `|buy − sell| / (buy + sell)`, at least `minImbalance`.

The alert spans the closing window, and names the dominant side.

## Parameters

| Parameter                            | Default | Why                                                                                                                                                                                                                                                                                             |
| ------------------------------------ | ------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `markingTheClose.closingWindowNanos` | 5 min   | "The final minutes". Long enough to hold a deliberate campaign, short enough that it is genuinely the close. At ten minutes ordinary end-of-day repositioning dominates.                                                                                                                        |
| `markingTheClose.volumeMultiple`     | 4       | Closing volume is routinely 2–3× the session mean for entirely structural reasons; a threshold below that fires every day on every symbol and means nothing. Four is above the structural level while still catching a real push. This is the parameter most likely to need per-venue retuning. |
| `markingTheClose.minImbalance`       | 0.35    | 35% one-sided — roughly a 2:1 split. Ordinary closing flow is close to balanced. Requiring more than half is too strict: a push is layered on top of the normal two-sided base, so the _net_ imbalance stays moderate even when the push is large.                                              |
| `markingTheClose.minBaselineNanos`   | 30 min  | Below half an hour of pre-window session there is not enough to average, and a partial session's baseline would be arbitrary.                                                                                                                                                                   |
| `markingTheClose.minClosingShares`   | 5,000   | A floor so a pathologically quiet session cannot produce a huge multiple off a near-zero baseline.                                                                                                                                                                                              |

## Known false-positive modes

- **This is the least specific of the five, by some distance.** Every legitimate
  reason to trade at the close — index rebalancing, ETF creation and redemption,
  fund flows, expiry hedging, MOC imbalance publication — produces elevated,
  frequently one-sided volume in exactly this window. On an index rebalance day this
  rule will fire on the whole market, and every one of them will be legitimate.
- **The sample day is the wrong shape to calibrate on.** The LOBSTER extract runs
  09:30–16:00 but is a _level-10 window_ on one name, so its closing volume is a
  fraction of the real closing volume — most of which crosses in the closing auction,
  which does not appear in this feed at all. Thresholds calibrated here are indicative
  and would need revisiting against a feed that includes the auction.
- **One alert, no attribution.** The window either qualifies or it does not; the rule
  cannot say who traded. Unlike the other four it does not even name orders, because
  the claim is about aggregate flow.
- **Boundary sensitivity.** A campaign that starts six minutes before the close is
  partly outside the window and dilutes its own signal. Widening the window trades
  that against far more legitimate flow.
- **Session end is defined by the data.** If a session was truncated during ingest,
  the "close" is wherever the file stopped, and the final five minutes of a truncated
  file are not the close of anything.
