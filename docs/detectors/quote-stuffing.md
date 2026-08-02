# Quote stuffing

`DetectorType.QUOTE_STUFFING`

## The market structure

Quote stuffing is the deliberate generation of order messages with no intention of
trading — placing and cancelling at a rate that consumes bandwidth and processing
budget in other participants' systems, and clutters the book with liquidity that
evaporates on approach. The economics are in the _load_, not in any individual
order, so the signature is a **rate** rather than a shape.

Two things together make it recognisable:

- **A message rate far above the surrounding norm.** Not merely busy — busy is
  normal at the open, on news, and around the close.
- **Almost no fills.** This is the load-bearing half. A genuine burst of activity
  during a fast market _trades_. A stuffing burst does not, because trading was
  never the point.

## The participant problem, and what this rule actually groups

The task specifies "message rate for a single participant proxy". **LOBSTER has no
participant identifier**, and `docs/data-format.md` §9.4 records that even Order ID's
uniqueness scope is unstated and is not relied on anywhere in this repository. There
is no participant to key on and no honest way to manufacture one.

So this detector defines its proxy explicitly:

> **The proxy is a (side, price level) pair.** Activity is grouped by the price it
> happens at, not by who did it.

The reasoning: a stuffing algorithm hammers a small number of price points, usually
at or near the touch, because that is where messages are cheapest to justify and most
disruptive. Grouping by price recovers most of a single actor's burst without
claiming to know who they are. It also has the property that a _genuinely_ busy price
— the touch during a fast market — is exactly the case the fill-rate test is there to
exclude.

What the proxy is **not**:

- It is **not a participant.** Two algorithms quoting the same level are one group
  here. An alert names a price, never an actor.
- It **splits** a real actor who works several levels at once. A stuffer spread
  across ten prices may fall under the per-level threshold at each.

A venue-wide rate was the alternative and was rejected: it detects "the market was
busy", which is a market condition rather than anybody's conduct, and it fires on
every open and every close.

## The rule

Within a rolling `windowNanos` at a single (side, price):

1. At least `minMessages` order messages — new limit orders, cancels and deletes.
2. A fill ratio at or below `maxFillRatio`, where the ratio is
   `executed messages / total messages` in the same window.
3. At least `minCancels` of the messages are cancellations, so a burst of pure
   additions (a large order being worked in slices) does not qualify.

The alert spans the window that tripped it. After firing, the level is suppressed for
`cooldownNanos` so a sustained storm produces a handful of alerts rather than one per
message.

## Parameters

| Parameter                        | Default | Why                                                                                                                                                                                                                                                                                                                   |
| -------------------------------- | ------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `quoteStuffing.windowNanos`      | 100 ms  | Long enough to hold a real burst, short enough that ordinary activity cannot accumulate into one. At 100 ms a human sees a single instant; a machine sends thousands of messages.                                                                                                                                     |
| `quoteStuffing.minMessages`      | 50      | 50 messages in 100 ms at _one price_ is 500/second at a single point in the book. The sample day averages roughly 17 messages/second across the entire book, so this is two orders of magnitude above the norm — deliberately, because the norm at the touch during a fast market is much higher than the daily mean. |
| `quoteStuffing.maxFillRatio`     | 0.02    | "Near-zero fill rate", quantified. One fill in fifty messages. A genuine fast market at the touch fills far more often than that; a stuffing burst approaches zero.                                                                                                                                                   |
| `quoteStuffing.minCancels`       | 20      | Roughly 40% of the message threshold. Distinguishes churn from a one-directional burst of placements.                                                                                                                                                                                                                 |
| `quoteStuffing.cooldownNanos`    | 1 s     | Without it, a two-second storm at 500 msg/s produces a thousand alerts describing one event.                                                                                                                                                                                                                          |
| `quoteStuffing.maxTrackedLevels` | 256     | A bound. Price levels are created and abandoned all day; the window map evicts oldest-first.                                                                                                                                                                                                                          |

## Known false-positive modes

- **The touch during a fast market.** The best bid and offer of a liquid name are
  repriced constantly, and at moments of stress the rate at a single price can be
  enormous. The fill-ratio test is the only thing separating this from a stuffing
  burst, and during a genuinely fast market fills do happen — which is what makes
  the ratio work. A fast market where the price _runs away_ without trading at that
  level is the residual false positive.
- **The proxy is a price, not a person.** Several participants quoting the same
  level aggressively aggregate into one alert that describes none of them. Conversely
  a real stuffer working ten levels may evade the per-level threshold entirely. This
  is a limitation of the data, not of the threshold.
- **Open and close.** Both have elevated message rates for structural reasons.
  Marking-the-close territory overlaps here.
- **Cancel-replace strategies.** Maintaining a quote against a moving reference
  price generates exactly this pattern legitimately, and if the quote is never at a
  price that trades, the fill ratio stays at zero.
- **The windowed extract undercounts.** A level-10 feed only carries messages inside
  the window, so activity at prices outside the top ten is invisible. Real stuffing
  often happens well away from the touch, where it is cheapest — and this data cannot
  see it at all. This detector systematically under-reports for that reason.
