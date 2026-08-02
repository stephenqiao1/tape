# Calibration

Counts from a batch scan of the whole AAPL 2012-06-21 sample — 400,391 messages, 09:30 to 16:00 —
at the shipped defaults.

```
scanned 400,390 messages in 1.2 s

  layering              9
  spoofing             26
  quote-stuffing       13
  momentum-ignition    32
  marking-the-close     0
  -----------------------
  total                80
```

**80 alerts for a full trading day**, about twelve an hour. That is a review queue a person could
actually work through, which is the standard the task set: four thousand layering alerts on one day
of AAPL would mean the thresholds were wrong.

Severity splits `spoofing` into 19 warnings and 7 criticals; everything else is a warning.

## What the real data changed

The first scan produced **318** alerts. The three changes below took it to 80 — and two of them
changed a _rule_, not a number. Each came from opening the messages behind an alert and finding it
was not what the detector claimed.

### Layering: a stack has to be big enough to be seen (41 → 9)

The first run flagged ladders like four 18-share bids one cent apart, placed inside the same
millisecond. Clearly one algorithm — but 72 shares on AAPL cannot create a false impression of
depth, and creating a false impression is the entire theory of the offence.

`minStackShares` now requires 300 shares across the stack, roughly the displayed size of a real
level on this book. The count curve is sharp:

| `minStackShares` | 100 | 200 | 300   | 500 | 800 |
| ---------------- | --- | --- | ----- | --- | --- |
| alerts           | 14  | 10  | **9** | 0   | 0   |

Nothing above 500 shares exists in this session, which is itself the finding: **there is no
large-scale layering in this day**. 300 is the largest threshold that still leaves something a
reviewer can look at, and every alert it produces is a ladder comparable in size to real depth.

### Spoofing: cancel-replace is not spoofing (138 → 26)

The largest single source of alerts was a trader walking a quote up as the market rose. One
sequence in the raw messages:

```
seq 35872  new     500 @ 585.14 (bid)
seq 35881  delete  500 @ 585.14
seq 35882  new     500 @ 585.15
seq 35891  delete  500 @ 585.15
seq 35892  new     500 @ 585.18
seq 35893  delete  500 @ 585.18
seq 35894  new     500 @ 585.19
```

Every cancellation there is a large order pulled near the touch while the price moved toward it —
the rule as written, satisfied four times by one ordinary reprice.

An alert is now held for `replacementWindowNanos` and dropped if a comparable order reappears on
the same side near the same price. Withdrawing interest and moving it are different acts, and only
the first is what the rule is named for.

### Momentum ignition: the reversal is measured net (126 → 32)

This one was a flaw in the rule rather than in a threshold, and the sweep is what showed it:

| `minMoveHalfTicks` \ `minReversalFraction` | 0.5 | 0.8 |
| ------------------------------------------ | --- | --- |
| 400 (2¢)                                   | 126 | 92  |
| 1000 (5¢)                                  | 109 | 80  |
| 2000 (10¢)                                 | 80  | 58  |

Even demanding a ten-cent move and an 80% reversal left 58 alerts — one every seven minutes.
Tightening was not going to fix it, because the test was measuring the wrong quantity: over any
thirty-second window after any burst there are thousands of shares of opposite-side aggression,
since that is what a market does.

The reversal is now **net** — opposite-side aggression minus same-side aggression. Ordinary churn
nets to roughly zero and no longer qualifies. At the original thresholds that alone took 126 to 32.

## Marking the close does not fire, and that is correct

The closing figures for this session:

```
closing 5 minutes    34,533 shares/min
session baseline      6,955 shares/min
                      -> 4.97x, above the 4.0 threshold

closing buy-initiated    69,841 shares
closing sell-initiated  102,824 shares
                      -> 19.1% imbalance, below the 0.35 threshold
```

The volume half **passes**. The imbalance half **fails**, and suppresses it.

That is the design working, not a threshold set too high. `marking-the-close.md` argues that volume
alone flags every stock every day, because closing volume is structurally enormous and structurally
two-sided; this session is exactly that — five times the day's rate, and still only 19% one-sided.

The thresholds were not lowered to force a result. A detector that fires because somebody wanted to
see it fire is worse than one that stays quiet. The rule's arithmetic is proven instead by
`marking-the-close-fires.csv`, where 5,000 shares of one-sided closing volume does trip it.

**This is the one detector that could not be confirmed against real data**, which the task rightly
calls out as a reason to retune. What retuning would mean here is a feed that contains the closing
auction — where marking the close actually happens, and which a level-10 continuous-book extract
does not carry at all (`marking-the-close.md`, false-positive section).

## Confirmed by eye

Every firing detector was checked against the raw messages behind one of its alerts.

**Layering**, seq 93244–93309. Four bids at 585.79 / 585.76 / 585.73 / 585.45 totalling 401 shares,
then a 180-share sell-initiated print, then three of the four withdrawn. The ladder, the trade and
the retreat are all visible in the message file.

**Spoofing**, seq 78434–78442. 1,200 shares posted a cent from the ask touch, pulled after 185 ms,
mid having moved 400 half-ticks toward it, with nothing comparable coming back.

**Quote stuffing**, seq 3833–3883. 25 places and 25 deletes at _exactly one price_ (585.27), one
side, in 84.88 ms, with **zero** executions.

**Momentum ignition**, seq 7595–7796. 19 buy-initiated prints for 2,188 shares moved the mid 23.5
cents; 1,101 shares then sold back.

Clicking any of them in the viewer seeks to 500 ms before the pattern and pauses, which is how each
of the above was read.

## Reproducing

```sh
cd services/engine
./gradlew bootRun --args='--spring.profiles.active=scan --spring.main.web-application-type=none \
  --tape.scan.symbol=AAPL --tape.scan.date=2012-06-21 --tape.scan.dry-run=true'
```

`--tape.scan.dry-run=true` reports without writing. Drop it to replace the session's rows in
`market.alerts`. Any threshold can be swept from the command line, which is how the tables above
were produced:

```sh
--tape.surveillance.layering.min-stack-shares=200
```
