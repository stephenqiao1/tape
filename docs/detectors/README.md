# Detectors

Five rule-based manipulation detectors. **No model is involved anywhere in this
phase.** Detection is arithmetic over the message stream and the reconstructed book,
so the same input bytes produce the same alerts on any machine, forever — the same
property the rest of the repository exists to protect (`AGENTS.md`, preamble).

| Detector            | Doc                                          | Fires on                                                                             |
| ------------------- | -------------------------------------------- | ------------------------------------------------------------------------------------ |
| `LAYERING`          | [layering.md](layering.md)                   | Stacked one-sided orders, an opposite-side trade, then mass cancellation             |
| `SPOOFING`          | [spoofing.md](spoofing.md)                   | A large order near the touch, cancelled in milliseconds, after price moved toward it |
| `QUOTE_STUFFING`    | [quote-stuffing.md](quote-stuffing.md)       | A burst of messages at one price with almost no fills                                |
| `MOMENTUM_IGNITION` | [momentum-ignition.md](momentum-ignition.md) | An aggressive burst that moves price, then reverses                                  |
| `MARKING_THE_CLOSE` | [marking-the-close.md](marking-the-close.md) | Disproportionate one-sided aggression in the closing minutes                         |

## What an alert is

A fact about a span of the session, not about a single message:

- **detector type** and **severity**
- **seq range** and **timestamp range** of the implicated activity — the whole
  pattern, not just the message that completed it, so a viewer can seek to the
  start and watch it unfold
- a **structured evidence payload** (`jsonb`) naming the specific orders, prices,
  sizes and derived numbers the rule used

Evidence is typed in Java (`surveillance.evidence.*`) and serialised at the edge.
Every number a threshold was compared against appears in it, so an alert can be
argued with rather than merely believed.

## What these detectors are not

**They do not identify manipulation.** They identify _shapes_ that manipulation
tends to leave in a book. Every one of them has legitimate market behaviour that
produces the same shape — a market maker repricing a ladder looks like layering, an
iceberg replenishing looks like spoofing, a genuine news reaction looks like
momentum ignition. Each doc has a false-positive section, and those sections are the
most important part of each doc.

Output is a queue for a human to review, and the click-to-seek path in the viewer
exists so that reviewing means _watching the book at that moment_ rather than
reading a score.

## The participant problem

LOBSTER carries **no participant identifier**. `docs/data-format.md` §9.4 records
that even Order ID's uniqueness scope is unstated and is not relied on anywhere in
this repository.

That is a hard limit on what any of these can claim. Real surveillance runs on
attributed order flow, where "the same account placed and cancelled these forty
orders" is a fact rather than an inference. Here it is never a fact. Where a rule
needs to group activity — quote stuffing most obviously, layering by implication —
it groups by an explicitly named _proxy_, and the proxy is documented as an
assumption with its own failure modes. No detector claims to have found a
participant, because none of them can.

## Thresholds

Every threshold lives in `SurveillanceConfig`, is bound from `application.yml` under
`tape.surveillance`, and appears in exactly one place. There are no numeric literals
in detector bodies.

The defaults were chosen from market-structure reasoning first and then checked
against the AAPL 2012-06-21 sample — 400,391 messages, 6.5 hours. Where a threshold
moved after that check, the doc says what it was, what it became, and what the count
did. A detector firing thousands of times on one ordinary day is not a detector, and
tuning to that standard was part of the work rather than an afterthought.

Counts on the sample day are in [calibration.md](calibration.md).
