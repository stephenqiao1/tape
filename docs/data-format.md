# LOBSTER data format

What the LOBSTER CSVs contain, field by field, and which parts of it this
repository has actually verified against bytes.

**Source of truth.** LOBSTER's own "output structure" page, read in full at
`https://lobsterdata.com/info/DataStructure.php`. That page is now a
client-rendered SPA that serves an empty shell to non-browsers; the text quoted
here was read from the Internet Archive snapshot of **2025-02-07**
(`https://web.archive.org/web/20250207181031/https://lobsterdata.com/info/DataStructure.php`),
which is the last capture with the documentation body intact.

**Sample used for verification.** `AAPL`, `2012-06-21`, level 10 — the free
sample, 400,391 message rows covering 09:30:00.004241176 to 15:59:59.913117637.
See [Provenance](#provenance) for how it was obtained and checked.

Throughout, **Verified** means "checked against the sample file in this repo" and
**Spec only** means "stated by LOBSTER, not exercised by this sample". Anything
genuinely unclear is called out in [Ambiguities](#ambiguities-and-open-questions)
rather than guessed at.

---

## 1. The two files

LOBSTER emits one `message` file and one `orderbook` file per ticker per trading
day. Quoting the spec:

> LOBSTER generates a 'message' and an 'orderbook' file for each active trading
> day of a selected ticker. The 'orderbook' file contains the evolution of the
> limit order book up to the requested number of levels. The 'message' file
> contains indicators for the type of event causing an update of the limit order
> book in the requested price range.

Naming convention, as produced by the sample:

```
<TICKER>_<YYYY-MM-DD>_<START_MS>_<END_MS>_message_<LEVELS>.csv
<TICKER>_<YYYY-MM-DD>_<START_MS>_<END_MS>_orderbook_<LEVELS>.csv
```

`START_MS` / `END_MS` are milliseconds after midnight bounding the requested
session: `34200000` = 09:30:00 and `57600000` = 16:00:00.

Physical format, **verified**: plain ASCII, comma-separated, **no header row**,
Unix `LF` line endings, trailing newline at end of file. No quoting, no escaping,
no empty fields.

> The 'message' and 'orderbook' files can be viewed as matrices of size (Nx6) and
> (Nx(4xNumLevel)), respectively, where N is the number of events in the requested
> price range and NumLevel is the number of levels requested.

**Verified**: message file is exactly 6 columns on all 400,391 rows; orderbook is
exactly 40 columns (4 × 10 levels) on all 400,391 rows; the two files have equal
row counts.

---

## 2. Message file column layout

Six columns, in this order:

| #   | Column     | Type            | Meaning                                      |
| --- | ---------- | --------------- | -------------------------------------------- |
| 1   | Time       | decimal seconds | Seconds after midnight (see §4)              |
| 2   | Event Type | integer 1–7     | What happened (see §3)                       |
| 3   | Order ID   | integer         | "Unique order reference number"              |
| 4   | Size       | integer         | "Number of shares"                           |
| 5   | Price      | integer         | "Dollar price times 10000" (see §5)          |
| 6   | Direction  | integer ±1      | Side of the **resting limit order** (see §6) |

Row 1 of the sample, verbatim:

```
34200.004241176,1,16113575,18,5853300,1
```

read as: at 09:30:00.004241176, a new limit order (type 1), id 16113575, for 18
shares at $585.33, on the **buy** side.

---

## 3. The seven event types

Quoted verbatim from the spec:

| Code | Official description                                | In this sample |
| ---- | --------------------------------------------------- | -------------- |
| 1    | Submission of a new limit order                     | 191,015 rows   |
| 2    | Cancellation (partial deletion of a limit order)    | 3,260 rows     |
| 3    | Deletion (total deletion of a limit order)          | 171,126 rows   |
| 4    | Execution of a visible limit order                  | 23,658 rows    |
| 5    | Execution of a hidden limit order                   | 11,332 rows    |
| 6    | Indicates a cross trade, e.g. auction trade         | **0 rows**     |
| 7    | Trading halt indicator (detailed information below) | **0 rows**     |

Note the 2-versus-3 distinction: **2 is a partial cancel** (some shares removed,
order remains), **3 is a full delete** (order gone). Both reduce displayed size;
only 3 removes the order.

Types 6 and 7 do not occur in this sample. Everything below about them is
**spec only** — this repository has never seen one.

### Type 7 in detail (spec only)

> When trading halts, a message of type '7' is written into the 'message' file.
> The corresponding price and trade direction are set to '-1' and all other
> properties are set to '0'.
> Should the resume of quoting be indicated by an additional message in NASDAQ's
> Historical TotalView-ITCH files, another message of type '7' with price '0' is
> added to the 'message' file. Again, the trade direction is set to '-1' and all
> other fields are set to '0'.
> When trading resumes a message of type '7' and price '1' (Trade direction '-1'
> and all other entries '0') is written to the 'message' file. For messages of
> type '7', the corresponding order book rows contain a duplication of the
> preceding order book state.

So for type 7 the **Price column is not a price** — it is a sub-code:

| Price value | Meaning         |
| ----------- | --------------- |
| `-1`        | Trading halted  |
| `0`         | Quoting resumed |
| `1`         | Trading resumed |

Direction is always `-1` and carries no side information. Order ID and Size are
`0`. A parser that treats type-7 Price as a price will produce garbage; a
reconstruction that applies type 7 to the book will corrupt it (the book state is
unchanged across a halt message).

> To keep the output structure as clean as possible, the reason for the trading
> halt is not included in the output.

### Events LOBSTER discards

> Beyond the usual limit order activities - submissions, cancellations, deletions
> and executions - NASDAQ's Historical TotalView-ITCH files contain other messages
> such as net order imbalances indicators. These messages are ignored and skipped
> by the limit order book reconstruction algorithm, since they do not affect the
> evolution of the limit order book.

Consequence: the message file is **not** a complete ITCH feed, and there are no
sequence numbers. Row order is the only ordering there is.

---

## 4. Time

> Time: Seconds after midnight with decimal precision of at least milliseconds and
> up to nanoseconds depending on the period requested

**Verified** in the sample: minimum `34200.004241176`, maximum
`57599.913117637`, monotonically non-decreasing across all 400,391 rows (zero
inversions).

### Trailing zeros are stripped — the trap

The number of digits after the decimal point **varies row to row**, because
trailing zeros are not written:

| Decimal places | Rows in sample |
| -------------- | -------------- |
| 9              | 360,412        |
| 8              | 36,025         |
| 7              | 3,593          |
| 6              | 310            |
| 5              | 48             |
| 4              | 3              |

Row 2 of the sample is `34200.00426064` — **eight** digits, not nine. It means
34200.004260640 seconds, i.e. `...640` nanoseconds, not `...064`.

A parser that concatenates the fractional digits and assumes nine places is wrong
on 9.99% of this file, by factors of 10 to 100,000. The correct conversion is to
**right-pad the fractional part to exactly 9 digits**:

```
nanos = wholeSeconds * 1_000_000_000 + rightPad(fractionalDigits, 9)
```

Every row in this sample has a decimal point, but a well-formed parser should
accept an integral time (`34200`) as zero nanoseconds.

Do not parse this field as `double`. A `double` has 52 bits of mantissa; 57,599.9
seconds at nanosecond resolution needs ~46 bits for the integer nanosecond count,
and round-tripping through binary floating point does not reliably reproduce the
decimal digits. Parse the two sides of the decimal point as integers.

### Time zone — not stated by the spec

The spec never names a time zone. `34200` seconds = 09:30:00 and the data ends at
16:00:00, which is the NASDAQ session in **US Eastern Time**, so these are
Eastern wall-clock times on the trading date — but this is inference from the
session bounds, not a documented guarantee. See
[Ambiguities](#ambiguities-and-open-questions).

---

## 5. Price

> Price: Dollar price times 10000 (i.e. a stock price of $91.14 is given by 911400)

So the unit is **1/10000 of a dollar**, i.e. a hundredth of a cent. Price is
always an integer; there is no decimal point in the column.

**Verified**: across the sample, message prices for types 1–5 run from `5773500`
to `5883200`, i.e. **$577.35 to $588.32** — consistent with AAPL's actual range on
2012-06-21.

Prices are exact integers and must stay integers end to end. Converting to
`double` or `BigDecimal` anywhere in the pipeline is both unnecessary and lossy in
the first case; `AGENTS.md` §4 forbids it.

Note the spec's own wording says "dollar price times 10000", so `5853300` is
$585.33 exactly, not $5853.30 or $58533.

### Unoccupied price levels (spec only)

> When the selected number of levels exceeds the number of levels available, the
> empty order book positions are filled with dummy information to guarantee a
> symmetric output. The extra bid and/or ask prices are set to -9999999999 and
> 9999999999, respectively. The corresponding volumes are set to 0.

**Not present in this sample** — AAPL had at least 10 occupied levels on both
sides at every one of the 400,391 snapshots (`grep` for either sentinel returns
zero rows; no zero-volume slot exists in the first 200,000 rows). Any code that
handles these sentinels is therefore untested against real data here.

Note the asymmetry: the **bid** sentinel is `-9999999999` and the **ask** sentinel
is `+9999999999`, chosen so that sorting still works. Both are outside `int`
range; they need `long`.

---

## 6. Direction — the sign convention

> Direction:
> -1: Sell limit order
> 1: Buy limit order
>
> Note: Execution of a sell (buy) limit order corresponds to a buyer (seller)
> initiated trade, i.e. buy (sell) trade.

This is the single most misread field in LOBSTER, so, precisely:

**Direction always describes the side of the resting limit order**, never the side
of the aggressor. It is a property of the order the event happened _to_.

| Direction | The resting order is         | For an execution (type 4/5), the trade was |
| --------- | ---------------------------- | ------------------------------------------ |
| `1`       | a **buy** limit order (bid)  | **seller**-initiated — a sell trade        |
| `-1`      | a **sell** limit order (ask) | **buyer**-initiated — a buy trade          |

So if you want signed trade flow (aggressor direction), you must **negate**
Direction on execution events. Taking Direction at face value as trade sign gives
you exactly the wrong answer.

**Verified empirically.** Treating `1` as the bid side and `-1` as the ask side,
the size change at the message's price level in the orderbook file matched the
message size on **19,135 out of 19,135** comparable events in the first 60,000
rows (100%). A flipped convention would have failed essentially all of them.

**Verified**: only `1` and `-1` occur — 175,580 and 224,811 rows respectively. No
zeros, no other values.

---

## 7. Orderbook file column layout

Columns repeat in groups of four, one group per level, ask before bid:

```
Ask Price 1, Ask Size 1, Bid Price 1, Bid Size 1,
Ask Price 2, Ask Size 2, Bid Price 2, Bid Size 2,
... up to Ask/Bid Price/Size <NumLevel>
```

For the level-10 sample that is 40 columns. Level 1 is the best (inside) price;
level 2 the second best, and so on.

Row 1 of the sample, first 8 columns:

```
5859400,200,5853300,18,5859800,200,5853000,150
```

— best ask $585.94 for 200 shares, best bid $585.33 for 18 shares; second ask
$585.98 for 200, second bid $585.30 for 150.

Prices are in the same 1/10000-dollar units as the message file. Sizes are shares.

> The term 'level' refers to occupied price levels. The difference between two
> levels in the LOBSTER output is not necessarily the minimum tick size.

Levels are **occupied** price points, so level 2 is not "one tick behind level 1";
it is the next price at which anything rests. Do not infer tick size from level
spacing.

---

## 8. How the two files line up

> The k-th row in the 'message' file describes the limit order event causing the
> change in the limit order book from line k-1 to line k in the 'orderbook' file.

That is: **orderbook row k is the state of the book _after_ message k has been
applied.** Both files are 1-indexed here and have equal row counts, so orderbook
row 1 is the state after the very first message — the pre-open state is not in the
file.

The spec's worked example:

> The limit order deletion (event type 3) in the second line of the 'message' file
> removes 100 shares from the ask side at price 118600. The change in the
> 'orderbook' file from line one to two corresponds to this removal of liquidity.
> The volume available at the best ask price of 118600 drops from 9484 to 9384
> shares.

**Verified** against the real sample rather than the example. For each of the
first 60,000 message rows of type 1–4 whose price appears at some level in both
the preceding and the following orderbook row, the size delta equalled `+Size` for
type 1 and `-Size` for types 2, 3 and 4 — 19,135 of 19,135 events, 100%. Two
worked cases from the sample:

| Msg row | Type | Price   | Direction | Size | Book size before | after |
| ------- | ---- | ------- | --------- | ---- | ---------------- | ----- |
| 7       | 1    | 5859300 | -1 (ask)  | 100  | 18               | 118   |
| 11      | 3    | 5859300 | -1 (ask)  | 18   | 118              | 100   |

---

## 9. Ambiguities and open questions

Listed rather than guessed at, per the task's instruction and `AGENTS.md` §5
("No invented facts").

1. **Time zone is never stated.** The spec says only "seconds after midnight". The
   session bounds (34200 = 09:30:00, 57600 = 16:00:00) imply US Eastern wall-clock
   on the trading date, and NASDAQ ITCH timestamps are Eastern, but LOBSTER does
   not say so. Midnight of _which_ zone therefore rests on inference. This matters
   downstream because `AGENTS.md` mandates UTC storage: converting these to an
   absolute instant requires assuming `America/New_York` **and** handling DST for
   the trading date. This repo currently stores nanos-after-midnight only and does
   not convert to an absolute instant, which sidesteps the question. Resolve it
   before any UTC conversion is written.

2. **Direction on hidden executions (type 5) is not explicitly documented.** The
   spec's Direction note is phrased for limit orders generally. By consistency it
   should be the side of the resting _hidden_ order, and the sample's type-5 rows
   carry both `1` and `-1`, but LOBSTER never states it. Treated here as "resting
   order side", flagged as unconfirmed.

3. **Order ID for hidden executions is 0.** **Verified**: all 11,332 type-5 rows
   have Order ID `0`, and no other event type ever has Order ID `0`. The spec says
   only "unique order reference number" and never mentions the `0` convention.
   Hidden orders have no public reference number, so `0` is evidently a sentinel —
   but it is undocumented, and `0` must not be treated as a real order id.

4. **Uniqueness scope of Order ID is unstated.** "Unique order reference number"
   does not say unique within the day, within the ticker, or globally; nor whether
   ids are reused across days. Not relied upon here.

5. **A typo in LOBSTER's own orderbook example.** The spec's illustrative
   orderbook table shows Ask Price 1 as `1186600` (seven digits) while the
   accompanying message and narrative both use `118600` (six digits), and the
   neighbouring levels are `118700` / `118500`. The `1186600` is a typo for
   `118600`. Mentioned so nobody derives a scaling rule from it — the real scaling
   rule is §5.

6. **Types 6 and 7 are undemonstrated.** No cross trade and no trading halt occurs
   in this sample, so the type-7 Price sub-code semantics (§3) and the "orderbook
   row duplicates the preceding state" behaviour are unverified. The spec gives no
   detail at all on what the other columns mean for a **type 6** cross trade —
   whether Direction and Order ID are meaningful is unknown.

7. **Sentinel values for unoccupied levels are undemonstrated** (§5). Untested
   against real data here.

8. **No sequence numbers and no gap detection.** LOBSTER strips the ITCH messages
   that do not affect the book, so consecutive rows are not consecutive feed
   events, and there is no field with which to detect a dropped row. Integrity
   rests entirely on the file checksum.

9. **Ties in Time carry no intra-timestamp ordering field.** Multiple events can
   share a timestamp; row order is the only tiebreak. Any reconstruction must
   preserve file order and must not sort by time.

---

## 10. The window is lossy — what the message file cannot tell you

This is the single most consequential property of the format, it is not stated
anywhere in LOBSTER's documentation, and it decides what a reconstruction can
honestly claim.

The spec says only that N is "the number of events **in the requested price
range**". The consequence: **events at prices outside the top-10 window are not in
the message file at all.** Liquidity therefore appears at and disappears from the
10th level with no message accounting for it.

Measured across all 400,390 row-to-row transitions of the sample, comparing the
change LOBSTER's orderbook file shows against the change the corresponding message
implies:

| Transition                                                   | Count            |
| ------------------------------------------------------------ | ---------------- |
| Fully explained by its message                               | 189,448 (47.32%) |
| Unexplained change confined to the **deepest** visible level | 210,942 (52.68%) |
| Unexplained change **strictly inside** the window            | **0** (0.00%)    |

Two consequences follow, and they pull in opposite directions:

- **You cannot reconstruct the top 10 from the message file.** Not with a better
  parser, not with a better book. The information is not there. A book replayed
  from messages alone first disagrees with the file at the top of book by row 441,
  and disagrees on 99.2% of rows thereafter, because a level that vanished
  invisibly stays in your book and eventually floats up into view.
- **You can reconstruct the top 9 exactly**, for the entire day, provided the
  window edge is re-anchored from the orderbook file after each row. Zero
  divergences over 400,391 rows.

Worked example, rows 1–13 of the sample. Message 4 adds an ask at `5859100`,
better than anything visible, so the window slides and `5879000` drops off the
bottom. Messages 5 and 6 push `5876500` and `5873900` off in turn. Message 11
deletes `5859100`, a slot frees, and `5873900` returns. Message 13 deletes
`5859200`, another slot frees — and LOBSTER brings back `5879000`, **skipping**
`5876500`. That level was removed while out of view. No message in the file ever
mentions price `5876500`.

A further consequence for anyone starting a book mid-session: **8,381 messages
(0.71% of cancels, 3.60% of deletes, 9.27% of executions) reduce orders that were
resting before the file begins** and were never submitted within it. A
reconstruction must model unattributed volume rather than reject these.

The engine handles this explicitly rather than silently: pre-existing volume is
held in a per-level pool with a synthetic negative order id, and re-anchoring is a
separate, named operation (`OrderBook.resyncLevel`) that a caller has to ask for.

---

## Provenance

The free sample is **no longer publicly downloadable**. LOBSTER rebuilt their site
as a single-page app whose server returns `HTTP 200` with an HTML shell for every
path — including `.../LOBSTER_SampleFile_AAPL_2012-06-21_10.zip`. An unchecked
download therefore writes a web page to disk with a `.zip` name and no error.
Samples are now gated behind trial registration (`/trial`) or proof of purchase of
the LOBSTER book (`/book-sample`).

`scripts/fetch-data.sh` handles this: it tries a locally supplied zip, then the
official URL (rejecting the HTML shell by testing the archive rather than trusting
the status code), then a mirror pinned to immutable commit SHAs — and verifies
SHA-256 before anything is written into `data/`.

| File                   | Bytes      | SHA-256                                                            |
| ---------------------- | ---------- | ------------------------------------------------------------------ |
| `..._message_10.csv`   | 16,641,275 | `6562394b996138d5c4527b1282e77a1a385e844110550c34628fbd73bc5411e5` |
| `..._orderbook_10.csv` | 93,481,244 | `ed75450031996e81bdc5fc985f6afe6851c81d7b2b39bccf13c56d845fe6ff5d` |

Confidence in these bytes rests on four independent checks, not on trusting a
mirror:

1. The **message** file is served by two unrelated GitHub repositories that agree
   **byte-for-byte** (identical SHA-256). The **orderbook** file is available from
   only one of them, so it is corroborated less strongly.
2. Structure matches the spec exactly: 6 and 40 columns, equal row counts, event
   types confined to 1–5, Direction confined to ±1, time monotonically
   non-decreasing.
3. Session bounds match the filename: first row 09:30:00.004241176, last row
   15:59:59.913117637.
4. Prices land in $577.35–$588.32, matching AAPL's real trading range on
   2012-06-21, and the message-to-orderbook coupling reproduces the spec's
   documented semantics on 19,135 of 19,135 checkable events.

A mirror serving doctored data would have to have preserved all four. That is
strong evidence, but it is not the same as a signed release from the vendor: if
you have LOBSTER access, drop the official zip into
`data/raw/nasdaq/AAPL/2012-06-21/` and re-run the script, which will prefer it and
confirm the digests above.
