# Building this with agents

What was delegated, what was not, what review caught, and what I would not hand to an agent again.

This document exists because "AI-assisted" is doing a lot of work in most descriptions of it, and
the interesting question is not whether an agent wrote the code. It is **what had to be true for
delegation to be safe**, and what happened when it was not.

---

## 1. The honest starting point

Every commit in this repository carries a `Co-Authored-By: Claude` trailer. The code was written by
an agent, in sessions, against a specification a human wrote and revised.

So the useful split is not "agent-built subsystems" against "hand-written subsystems". Nearly
everything is agent-written. The split that actually predicts quality is:

|                                                        |                                                                                                                        |
| ------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------------------- |
| **Specified tightly enough that delegation was safe**  | The book core, the ITCH decoder, the replay engine, the wire protocol, the persistence layer, the viewer's render path |
| **Delegated, then found to have been under-specified** | The detector thresholds, the LLM router policy, the demo's own storyboard                                              |
| **Not delegable, and kept by the human**               | The contract in [AGENTS.md](../AGENTS.md), what counts as ground truth, and every decision about what a number means   |

The third row is the point of the document.

---

## 2. What made delegation safe

### A contract written before the code

[AGENTS.md](../AGENTS.md) is the load-bearing artefact in this repository, and it was written first.
It is not style guidance. It is a list of things an agent will otherwise do, forbidden in advance:

- **§1, the purity rule.** No Spring, no I/O, no logging, no clock, no randomness, no environment
  inside `book/`. An agent reaches for `Instant.now()` the moment a timestamp is inconvenient,
  because it is locally the shortest path. Forbidding it in advance means the agent widens a
  parameter instead — which is the correct design, arrived at by constraint rather than by taste.
- **§2, golden files as ground truth.** "Regenerating a golden file is a deliberate act." Without
  that sentence, the failure mode is certain: a test goes red, the agent refreshes the fixture, the
  build goes green, and the reconstruction is now wrong in a way nothing will ever catch again.
- **§5, the review checklist.** Ten items, each naming a specific way agent code fails —
  unbounded collections, silent exception swallowing, casually added dependencies, invented vendor
  field names. It exists because these are not random errors. They recur.

### Ground truth that the agent did not produce

The strongest tests in this repository share one property: **the expected values come from
somewhere the agent could not reach.**

- The book is checked against LOBSTER's own `orderbook` file — the vendor's reconstruction, not
  ours. 400,391 comparisons.
- The ITCH decoder is checked against a Python decoder written independently from the same
  specification table, sharing no code. When the two disagree, one of them is wrong, and finding
  out which is real work rather than a fixture refresh.
- The browser suite's golden book is derived from the vendor file by a script, not from the
  engine's output.

This is the single highest-leverage practice here. An agent that writes both the implementation and
its expectations has proven that it is self-consistent, which is worth almost nothing. Tests are
only as good as the independence of the thing they compare against.

### Measurement instead of assertion

Claims that could be measured were measured, and the measurement was made part of the repository:
JMH for throughput, HotSpot's thread allocation counter for the zero-allocation claim, a real
headless browser with a `requestAnimationFrame` counter for the 120fps claim. An agent will state a
performance property confidently and be wrong; a benchmark either produces the number or it does
not.

---

## 3. What review caught

### The one that would have shipped: a guessed order side

**Where.** `Itch50MessageSource`, handling ITCH `U` (Order Replace).

**What the format does.** A replace is a cancel and an add in one message, carrying the original
order's reference, a new reference, a new size and a new price. It does **not** carry a side — the
replacement inherits the original's. So a reader must look the original up in its own index.

**What the agent wrote.** When the original was not in the index — normal when starting mid-stream,
because the order was already resting before the first byte was read — the first version recorded
the _new_ reference with a default side, then immediately removed it:

```java
// what was written
orders.put(newOrderRef, price, Itch50.SIDE_BUY, shares);   // <-- a guess
orders.removeAt(orders.find(newOrderRef));
```

**Why it survives every test you would think to write.** It compiles. It is `-Werror` clean. It
throws nothing. It does not allocate. The golden field-level tests pass, because they assert
decoded _fields_ and this is a bookkeeping decision downstream of decoding. The message counts are
unchanged. Nothing anywhere goes red.

**What it actually does.** Every later event on that new reference — every execute, cancel, delete —
resolves to a price and side that were invented. `OrderBook.reduce` looks a level up by price and
side, finds the wrong one, and either reduces a level that should not move or throws a
`BookIntegrityException` thousands of messages later with no connection to the cause. On a bid-side
order guessed as an ask, the book is silently wrong for the rest of the session.

**The fix**, and the principle it came from:

```java
if (slot < 0) {
    // The original was never seen, so neither half can be built. Not the add half either:
    // a replacement inherits the original's side, and the U message does not carry one.
    // Recording the new reference with a guessed side would make every later event on it
    // wrong on the ask when it belonged on the bid -- a wrong answer, where skipping is
    // only a missing one.
    unknownOrderEvents++;
    return false;
}
```

The count is exposed as `unknownOrderEvents()` and asserted to be **zero** in the book-consistency
test, because that test starts from the first byte of the day where nothing can legitimately be
missing. A number that should be zero, published and asserted, is how a skip stays honest instead
of becoming a silent drop.

**Why review caught it and tests did not.** It was caught by reading the branch and asking what the
guessed value would be used for afterwards. No test failure pointed at it. This is the shape of the
agent failure mode that matters: not code that breaks, but code that **decides something it had no
basis to decide** and returns a plausible value.

### Confidently wrong documentation attached to correct code

The ITCH 48-bit timestamp reads as an unsigned value out of a `getInt` and a `getShort`, both
masked. The code was right. The javadoc explaining _why_ claimed the mask on the high `int` was
"the whole trick" and started mattering "at or past 04:46:12".

Both claims were false, and measuring the golden slice showed it:

```
low-short sign bit set in 518 of 994 frames (52.1%)
high-int sign bit set in 0
the high int cannot go negative until ts >= 2^47 = 39.09 hours -- impossible intraday
```

The mask that actually matters is on the **low short**, and it is wrong on half of all real
messages if omitted. The one the comment praised cannot fire during a trading day at all.

This is worth more than the ORDER_REPLACE bug as a lesson, because the code was correct. Wrong
explanations are more dangerous than wrong code: they survive review, they teach the next reader
something false, and the next person to "simplify the redundant mask" removes the load-bearing one.
The fix was to measure and rewrite the comment with the measurement in it.

### A benchmark that could not fail

The load test parsed Prometheus output by matching `name{label=` — but Micrometer emits
`application` as the first label, so the heap metric never matched. It reported `n/a` and **passed
anyway**. A gate that cannot fail is worse than no gate, because it is credited.

Related, from the same harness: it compared a server counter scraped mid-run against client totals
accumulated to the end, and reported the client receiving more frames than the server had sent.
Both were measurement defects, not system defects — the engine had dropped nothing. Fixed by
scraping after teardown and by making any unreadable required metric a hard failure.

### An invented selector

The e2e suite scoped rows to `.ag-center-cols-container .ag-row`. That wrapper class is an AG Grid
internal that the version in use does not render, so the selector matched **nothing** and all 13
browser tests failed identically. A plausible-looking DOM structure, asserted rather than checked —
[AGENTS.md](../AGENTS.md) §5's "no invented facts" applied to a CSS class.

### A framework interaction nobody predicted

`@Lazy ReplayRegistry` broke the Spring context: `@Lazy` injects a CGLIB proxy and `ReplayRegistry`
is `final`. Caught by the build, four test failures, thirty seconds to fix. Included here as the
contrast — this is what a _harmless_ agent error looks like, and why "the build is green" is a much
weaker signal than it feels like.

### Errors of recall, caught by looking

Two facts were stated from memory and were wrong: the earliest NASDAQ ITCH 5.0 sample (recorded as
2018-10-19; the directory listing says **2018-01-30**), and a claimed `0x7FFFFFFF` market-peg price
convention that could not be verified and was deleted rather than published. Neither changed a
conclusion. Both would have been in a public document.

---

## 4. What I would not delegate

### The thresholds

The detectors' numbers are the product. They were set by scanning a real day, opening the messages
behind individual alerts, and deciding whether each one was actually the thing the detector claimed.
The first pass produced **318** alerts; the calibrated configuration produces **80**. Two of the
three changes that got it there changed a _rule_, not a number — because looking at the evidence
showed the rule was wrong, not the constant.

An agent will happily tune a threshold until the count looks reasonable. That is fitting to a number
somebody made up. Only a human can decide that a 500-share bid stepping 585.14 → 585.19 is one
ordinary reprice rather than four spoofs — and that judgement is what turned 138 spoofing alerts
into 26.

More sharply: **nothing in this repository is calibrated against a regulatory standard**, and no
agent can fix that. It needs a compliance function, a labelled dataset, and someone accountable.

### What counts as ground truth

Choosing to check the book against LOBSTER's own orderbook file, and to check the ITCH decoder
against an independently written one, are the two decisions that make the test suite mean anything.
An agent asked to "add tests" writes tests against its own understanding. The choice of an
adversarial oracle has to come from outside.

### Whether a limitation is disclosed

Every entry in the README's Limitations section is a decision to say something that makes the
project look weaker. An agent optimises for the artefact looking finished. The instinct to write
"the least specific of the five, by some distance" about your own detector is not one to delegate.

### Anything where a wrong answer is indistinguishable from a right one

This is the general rule the ORDER_REPLACE bug taught. Where the failure mode is a plausible value
rather than an exception — a guessed side, an inferred field, a default that silently stands in for
a missing input — an agent's output must be read line by line, or the design must be changed so the
guess is impossible. Preferring a _missing_ answer to a _wrong_ one is the pattern that shows up
throughout this codebase, and it came from being burned once.

---

## 5. What the process settled into

1. **Write the contract before the code.** Most of what review would otherwise catch, it forbids in
   advance.
2. **Find an oracle the agent cannot influence.** Vendor files, independent implementations,
   specifications. If there is no oracle, be honest that the test proves self-consistency.
3. **Measure anything measurable, and commit the measurement.** Benchmarks and counters, not
   adjectives.
4. **Read every branch that returns a default.** That is where the silent wrongness lives.
5. **Treat "all tests pass" as the beginning of review.** The agent may have written the tests.
6. **Publish the numbers that should be zero.** `unknownOrderEvents`, `unmatchedReductions`,
   `droppedFrames`. A skip that is counted is a decision; a skip that is silent is a bug.
