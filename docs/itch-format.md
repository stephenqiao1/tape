# NASDAQ TotalView-ITCH 5.0

What the binary feed contains, how this repository decodes it, and which parts of
that are verified against real bytes rather than taken from a table.

**Source of truth.** NASDAQ's _TotalView-ITCH 5.0_ specification for the field
layout, and the sample file itself for everything checkable. Where the two could
disagree, the file wins.

**Sample used for verification.** `12302019.NASDAQ_ITCH50` — 2019-12-30, the
smallest full-day archive NASDAQ publishes. A pinned 320 MiB prefix of the
archive, which decompresses to **821,362,684 bytes / 25,740,641 frames** covering
03:04:32.057543747 to 09:46:51.461281219 Eastern. See
[Provenance](#provenance).

Throughout, **Verified** means "checked against that file". Every offset, length
and encoding below is verified; the only things taken on the specification's word
alone are the _names_ of the seven message types this reader does not decode, and
§4 says so where they appear.

The reader is [`ingest/itch/`](../services/engine/src/main/java/dev/tape/engine/ingest/itch/);
the seam it shares with the LOBSTER CSV reader is
[`MessageSource`](../services/engine/src/main/java/dev/tape/engine/ingest/MessageSource.java).

---

## 1. Framing

The file is a flat sequence of frames. Each is a **2-byte big-endian length**
followed by that many bytes of message body. No file header, no checksum, no
separator, no trailer.

```
+--------+----------------------+--------+----------------------+
| len(2) |     body (len)       | len(2) |     body (len)       | ...
+--------+----------------------+--------+----------------------+
```

That length prefix is the only structure in the file, which has one consequence
worth stating plainly: **a decoder that loses alignment stays lost**. It does not
crash. It resumes mid-message and produces order references, prices and share
counts that are all in range and all fiction.

So the reader checks every frame's declared length against the length its own
message type must have, and throws `ItchFormatException` on a mismatch. That check
is the first place a lost alignment becomes detectable, and it costs one integer
comparison.

**Verified.** Across all 25,740,641 frames, every message type appears with
**exactly one** length — no exceptions, no variable-length messages:

| Type | Length | Count      | Type | Length | Count |
| ---- | ------ | ---------- | ---- | ------ | ----- |
| `A`  | 36     | 10,493,025 | `S`  | 12     | 3     |
| `D`  | 19     | 9,408,669  | `K`  | 28     | 3     |
| `U`  | 35     | 2,366,918  | `V`  | 35     | 1     |
| `I`  | 50     | 1,073,085  | `H`  | 25     | 8,902 |
| `F`  | 40     | 899,422    | `Q`  | 40     | 8,906 |
| `X`  | 23     | 735,313    | `R`  | 39     | 8,906 |
| `E`  | 31     | 403,477    | `Y`  | 20     | 8,925 |
| `L`  | 26     | 215,089    | `C`  | 36     | 7,802 |
| `P`  | 44     | 102,195    |      |        |       |

Every length matches the sum of its documented fields. That agreement is what
turns "these offsets are from the spec" into "these offsets are also what the feed
emits".

---

## 2. The common header

Every message body starts the same way:

| Offset | Size | Field           | Notes                                     |
| ------ | ---- | --------------- | ----------------------------------------- |
| 0      | 1    | message type    | an ASCII letter                           |
| 1      | 2    | stock locate    | the symbol's index in the Stock Directory |
| 3      | 2    | tracking number | NASDAQ internal                           |
| 5      | 6    | timestamp       | nanoseconds since midnight, unsigned      |
| 11     | —    | body            |                                           |

Everything is **big-endian**, and every integer is **unsigned**. Java has no
unsigned integer types, so every read has to say so; §3 and §5 are the two places
where forgetting is silent rather than loud.

The **stock locate** at offset 1 is the single most useful field in the header for
a reader that wants one symbol, and §7 is about why.

---

## 3. The 6-byte timestamp

Nanoseconds since midnight Eastern, as an **unsigned 48-bit** big-endian integer.

The reader takes it in two loads rather than six:

```java
long high = buffer.getInt(at)      & 0xFFFFFFFFL;
long low  = buffer.getShort(at + 4) & 0xFFFFL;
return (high << 16) | low;
```

Both masks are there, and they are **not equally important** — which is worth
knowing before somebody decides one of them is redundant:

- **`& 0xFFFFL` on the low short is essential.** `getShort` returns a signed
  value, so any timestamp whose low 16 bits are `>= 0x8000` sign-extends into a
  run of ones and corrupts the whole result. That is not an edge case. Measured
  across the golden slice it is **52.1% of frames** (518 of 994). A decoder
  missing this mask is wrong more often than it is right, and its output still
  looks like a plausible time of day.
- **`& 0xFFFFFFFFL` on the high int cannot bite intraday.** It would take a
  timestamp `>= 2^47`, which is 39.1 hours after midnight. It is there because the
  field is declared unsigned, and a decoder that is only accidentally correct is a
  decoder that breaks the day somebody hands it a different field width.

**Verified.** The first Add Order in the sample carries
`0d18c2ed8da2` = 14,400,000,724,386 ns = **04:00:00.000724386** — 724 microseconds
after NASDAQ's pre-market open, which is exactly where the first add of a day
belongs. Its low half is `0x8da2`, so it is one of the 52%. The sample's `S`
system event with code `'S'` ("start of system hours") decodes to 04:00:00.000198
— not approximately four in the morning, exactly it.

No overflow is possible in the composed value: a day is 86,400,000,000,000 ns,
comfortably inside 2^48.

---

## 4. Message types

Nine types are decoded. The offsets below are relative to the start of the message
body and are all **Verified** — every field of the first 100 messages of every one
of these types is asserted against an independently written decoder in
`Itch50GoldenTest`.

| Code | Length | Name                       | Fields (offset, size)                                                               |
| ---- | ------ | -------------------------- | ----------------------------------------------------------------------------------- |
| `S`  | 12     | System event               | eventCode(11,1)                                                                     |
| `R`  | 39     | Stock directory            | stock(11,8) — read only to build the locate table; never surfaced as an event       |
| `A`  | 36     | Add order                  | orderRef(11,8) buySell(19,1) shares(20,4) stock(24,8) price(32,4)                   |
| `F`  | 40     | Add order with attribution | …as `A`, plus attribution(36,4)                                                     |
| `E`  | 31     | Order executed             | orderRef(11,8) executedShares(19,4) matchNumber(23,8)                               |
| `C`  | 36     | Order executed with price  | …as `E`, plus printable(31,1) executionPrice(32,4)                                  |
| `X`  | 23     | Order cancel               | orderRef(11,8) cancelledShares(19,4)                                                |
| `D`  | 19     | Order delete               | orderRef(11,8)                                                                      |
| `U`  | 35     | Order replace              | originalRef(11,8) newRef(19,8) shares(27,4) price(31,4)                             |
| `P`  | 44     | Trade (non-cross)          | orderRef(11,8) buySell(19,1) shares(20,4) stock(24,8) price(32,4) matchNumber(36,8) |

### What is not decoded, and how much of the tape that is

Types outside this set are skipped by their length prefix without being decoded,
and **counted** — `messagesSkippedUnknownType()` — because "this decoder handles
nine types" is only a useful statement next to how much traffic it leaves on the
floor. In the sample that is **1,314,911 frames of 25,740,641 (5.1%)**:

| Type | Length | Count     | What it is                    |
| ---- | ------ | --------- | ----------------------------- |
| `I`  | 50     | 1,073,085 | Net order imbalance indicator |
| `L`  | 26     | 215,089   | Market participant position   |
| `Y`  | 20     | 8,925     | Reg SHO restriction           |
| `Q`  | 40     | 8,906     | Cross trade                   |
| `H`  | 25     | 8,902     | Stock trading action          |
| `K`  | 28     | 3         | IPO quoting period update     |
| `V`  | 35     | 1         | MWCB decline level            |

The lengths are in that table for a reason: the decoder never reads these, so their
names are the one thing here taken purely from the specification. Each observed
length matches the documented length for the name beside it, which is a check on
the naming rather than a decoration.

None of them move a displayed order book. `Q` is the one omission with real
consequence: the opening, closing and halt crosses are trades, and a consumer
building a trade tape rather than a book would need it. The book does not, and
`OrderBook` refuses LOBSTER's cross-trade type outright for the same reason
(`docs/data-format.md` §9), so decoding it here would produce an event with
nowhere to go.

---

## 5. Prices

4-byte **unsigned** with four implied decimal places, so `1605800` is $160.58.

This is the same unit LOBSTER documents as "dollar price times 10000"
(`docs/data-format.md` §5). The two formats agree exactly, so nothing converts and
nothing rounds, and no price anywhere in this repository is a `double`
(`AGENTS.md` §4).

Read into a `long`, not an `int`. The field is unsigned 32-bit, so a price above
$214,748.36 does not fit a signed `int` — rare, but Berkshire Hathaway A trades
above $400,000, and the failure mode is a _negative price_ rather than an
exception. `Itch50DecoderTest` pins that case at $400,000.

---

## 6. Symbols

8 bytes of ASCII, right-padded with spaces. Of the types this reader decodes they
appear on `R`, `A`, `F` and `P` and **nowhere else** — which is §7's whole
problem.

The reader packs them into a `long` rather than building a `String`, so comparing
a directory entry against the wanted set is one integer comparison. `"AAPL"` and
`"AAPL    "` pack to the same value, so a caller writes the short form.

A symbol longer than eight characters is **rejected**, not truncated: truncation
would silently match a different instrument, which is a wrong answer where
rejection is only a missing one.

---

## 7. What ITCH does not carry

This is the substantive difference between the two formats, and it is not a small
one.

A LOBSTER row carries price and direction on **every** event, including cancels
and executions — the vendor has already resolved them. ITCH does not. An `E`,
`C`, `X`, `D` or `U` names an **order reference and nothing else**: no price, no
side, no symbol beyond the locate code.

`OrderBook.reduce` looks a level up by price and side before it does anything
else. Handed a delete with neither, it cannot proceed. So a reader of ITCH has to
remember, for every live order, what price and side it was added at. That is
`ItchOrderIndex`, and it is the minimum state the format forces on its reader —
open addressing over four primitive arrays, because a `HashMap<Long, Order>` would
box the key, allocate a node and a value per order, and chase two pointers per
lookup.

Deletion repairs the probe chain rather than leaving a tombstone. A day of adds
and deletes into a tombstoned table degrades into a table of gravestones; over
200,000 add-and-delete pairs the table here does not grow at all
(`ItchOrderIndexTest`).

### The stock locate is what makes filtering cheap

A day of ITCH is every symbol on the tape — 8,906 of them in this sample. A
consumer following one name discards roughly 99.97% of the traffic, so _where_
that discard happens is the single biggest decision in the parser.

The reader filters on the **stock locate** at header offset 1, which every message
carries. Two bytes and one array load into a 64 KiB `boolean[]`, before any field
is decoded and before anything is built. Filtering on the symbol instead would be
impossible even in principle: most message types have no symbol field, so a
symbol-based filter would have to decode the message and look up the order — which
is exactly the work being avoided.

The locate codes are assigned by the feed's own `R` messages, which arrive before
any trading message, so the filter is _fed_ those as the decoder passes them.

### Replace is two events

A `U` is a cancel and an add in one message, and the book has no single operation
for that. It is surfaced as **two** events: a `DELETE` of the original for its full
_remaining_ size, then a `NEW_LIMIT_ORDER` at the replacement's price and size.

That is not an invention — LOBSTER does the same thing to the same underlying
message, which is what makes output from the two formats comparable at all. The
delete half is where the order index earns its place: the size to remove is the
original's remaining shares, which the `U` message does not carry, and the
replacement inherits the original's **side**, which it does not carry either.

If the original was never seen, **neither** half is emitted and the event is
counted in `unknownOrderEvents()`. Emitting the add half with a guessed side would
make every later event on the new reference wrong — an ask that belonged on the
bid — and that is a wrong answer where skipping is only a missing one.

### Type mapping

| ITCH    | `EventType`                  | Why                                                             |
| ------- | ---------------------------- | --------------------------------------------------------------- |
| `A` `F` | `NEW_LIMIT_ORDER`            | an order joins the book                                         |
| `X`     | `PARTIAL_CANCEL`             | shares removed, order stays                                     |
| `D`     | `DELETE`                     | order gone, for whatever it had left                            |
| `E` `C` | `VISIBLE_EXECUTION`          | a displayed order traded                                        |
| `P`     | `HIDDEN_EXECUTION`           | non-displayable liquidity traded; the visible book is unchanged |
| `U`     | `DELETE` + `NEW_LIMIT_ORDER` | see above                                                       |
| `S`     | _not surfaced_               | not a book event                                                |

`P` maps to `HIDDEN_EXECUTION` because that is what it is: a trade against
liquidity that was never displayed, so only the print is real. LOBSTER's type 5 is
the same event through the same lens (`docs/data-format.md` §3).

**Verified.** `P` messages in this sample carry order reference **0** on every one
of the first 100, which is why order reference `0` is safe as the order index's
empty-slot sentinel.

---

## 8. Zero allocation

The parser allocates **nothing per message**. Measured twice, by two mechanisms
that fail differently.

### Exactly, per message

`ItchAllocationTest` reads HotSpot's `getCurrentThreadAllocatedBytes()` either side
of a decode of 200 concatenated copies of the golden slice. That counter is an
exact count of bytes handed out of the thread's allocation buffers — not a sample,
and it sees objects the collector never reports because they died immediately,
which is exactly the kind this test exists to find. Both passes are warmed first,
or the first one measures the JVM starting up.

| Path                             | Messages | Bytes allocated | Per message |
| -------------------------------- | -------- | --------------- | ----------- |
| ITCH decode                      | 160,600  | **0**           | **0.0000**  |
| ITCH decode + enrich + normalise | 70,600   | **0**           | **0.0000**  |
| LOBSTER CSV                      | 1,000    | 211,056         | 211.1       |

Zero. Not "small", not "amortised" — the loop hands nothing to the allocator.

### And over the real 821 MB file

`./gradlew jmh -Pjmh.include=ItchParseBenchmark -Pjmh.profilers=gc`, which
measures the whole sample rather than a test slice:

| Benchmark                          | `gc.alloc.rate.norm` | `gc.alloc.rate`  | GCs in the run |
| ---------------------------------- | -------------------- | ---------------- | -------------- |
| `decodeEveryMessageOfEverySymbol`  | 0.024 B/op           | 2.3 MB/sec       | 1              |
| `scanEveryFrameKeepingOneSymbol`   | 0.023 B/op           | 5.7 MB/sec       | 2              |
| `normaliseOneSymbolIntoBookEvents` | 0.130 B/op           | 36.5 MB/sec      | 17             |
| `parseLobsterCsv`                  | **189.715 B/op**     | **1,566 MB/sec** | **701**        |

Those ITCH figures are **not** zero, and the difference from the table above is
worth a paragraph rather than a shrug — a hundredth of a byte per message is still
a byte somewhere.

It is the **fixed setup of each invocation**, which JMH divides across the
invocation's millions of operations. Every invocation builds a fresh
`ItchSymbolFilter`, which is a `boolean[65536]` and a `long[65536]` — 589,824
bytes — and the normalise benchmark also builds a fresh `ItchOrderIndex`, whose
four arrays at the default capacity of 131,072 slots come to 2,752,512 bytes. That
accounts for the residue completely:

| Benchmark         | Fixed bytes per invocation | ÷ ops      | = B/op  | Measured |
| ----------------- | -------------------------- | ---------- | ------- | -------- |
| `decodeEvery…`    | 589,824                    | 24,416,824 | 0.02416 | 0.024    |
| `scanEveryFrame…` | 589,824                    | 25,740,641 | 0.02291 | 0.023    |
| `normaliseOne…`   | 3,342,336                  | 25,740,641 | 0.12985 | 0.130    |

Three for three, to the last printed digit. Nothing is left over to be a
per-message allocation, which is the point: the two measurements agree, and the
one that looks non-zero is non-zero for a reason that is arithmetic rather than a
mystery.

The `gc.count` column carries the same story less precisely. Decoding 24.4 million
messages triggers **one** garbage collection; parsing 400,391 CSV rows triggers
**701**.

(LOBSTER reads 189.7 B/op here against 211.1 in the unit test because the unit test
runs the 1,000-row committed golden, where opening the file and the reader is
spread over a thousand rows instead of four hundred thousand. 189.7 is the truer
per-row figure.)

### Two decisions carry this

- **A cursor, not an iterator.** `next()` advances and the accessors describe the
  current message. On a full ITCH day an `Iterator<MarketMessage>` would be a
  quarter of a billion objects made to be thrown away. The cost is that a value
  read from the cursor cannot be kept; `materialise()` exists, is named so it is
  obvious at the call site, and is used by ingest where one allocation per row is
  irrelevant next to a database round trip.
- **The filter runs before the decode.** An unwanted message costs a two-byte read
  and an add to an offset.

The LOBSTER figure is the baseline, not a defect. A CSV reader that returns
records is the right shape for a CSV reader, and a text format has a floor a
binary one does not: its fields do not exist until they are parsed out of a line.

---

## 9. Throughput

`ItchParseBenchmark`, JMH 1.37, one fork, 5 warmup and 10 measurement iterations,
single-threaded. Apple M-series, JDK 21. The ITCH file is mapped in trial setup;
the LOBSTER file is opened fresh per invocation.

These are from a clean run. The `-prof gc` run in §8 reports different rates —
98.4M, 259.2M, 294.5M and 8.7M — because a profiler is attached and because the
two slowest entries here have wide intervals to begin with. The allocation
numbers come from that run and the throughput numbers from this one, and neither
table borrows from the other.

| Benchmark                          | Rate                    | Unit           |
| ---------------------------------- | ----------------------- | -------------- |
| `decodeEveryMessageOfEverySymbol`  | **100,280,207** ± 2.9M  | messages / sec |
| `scanEveryFrameKeepingOneSymbol`   | **239,797,860** ± 37.6M | frames / sec   |
| `normaliseOneSymbolIntoBookEvents` | **243,727,069** ± 14.8M | frames / sec   |
| `parseLobsterCsv`                  | **7,512,297** ± 1.9M    | rows / sec     |

Reading the table:

- **ITCH decodes 13.3× as many messages per second as the LOBSTER CSV path.**
  100.3M against 7.5M, both measured end to end from bytes on disk to fields a
  caller can read, through the same `MessageSource` interface, on the same
  hardware in the same JVM.
- **Filtering to one symbol runs at 240M frames/sec** — 2.4× the rate of decoding
  everything, because 25.7 million of the 25,740,641 frames never get past the
  two-byte locate test. The whole 821 MB file is scanned for one symbol in about
  107 ms.
- **Normalisation is free at this ratio.** 243.7M against 239.8M is a difference
  well inside overlapping error bars: only 8,897 of 25.7 million frames reach the
  order index, so its cost does not show. On an unfiltered stream it would.
- **The LOBSTER interval is wide** — ±25% against ITCH's ±3% — which is what
  400,391 short-lived objects per invocation look like in a throughput
  measurement. The allocation is visible in the variance, not only in §8.

What this comparison **cannot** do is separate the format from the
implementation. ITCH is binary with fixed offsets; LOBSTER is decimal text, and no
reader of a text format can avoid parsing digits. The gap is mostly the formats
and only partly the code. The two files are also different instruments on
different days, which does not affect a rate but does mean this is not the same
data in two encodings — no such pair exists (§11).

---

## 10. What is verified, and how

| Claim                                       | How                                                                                                                                                                                                |
| ------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Every field of every handled type           | `Itch50GoldenTest` — the first 100 messages of each of the nine types (803 in all) against `scripts/itch-golden.py`, a decoder written from the same field table sharing no code with the Java one |
| One frame, by hand                          | The first Add Order, byte for byte, in that test's javadoc, cross-checked against the world: 04:00:00.000724 is the pre-market open, and ARGX traded near $160 at the end of 2019                  |
| The 48-bit timestamp across its whole range | `Itch50DecoderTest` — 0, `0x7FFF`, `0x8000`, `0xFFFF`, one nanosecond before midnight, `2^47 - 1`, `2^48 - 1`                                                                                      |
| A lost frame alignment is detected          | `Itch50DecoderTest` — a frame whose length contradicts its type throws                                                                                                                             |
| Filtering happens before decoding           | `Itch50DecoderTest` — messages for other symbols are counted as filtered, never decoded                                                                                                            |
| The order index survives a day of churn     | `ItchOrderIndexTest` — 60,000 interleaved adds, reductions, deletes and reference reuses against a `HashMap`, plus deliberate hash collisions to exercise probe-chain repair                       |
| Zero allocation                             | `ItchAllocationTest` (§8)                                                                                                                                                                          |
| **The book that comes out is right**        | `ItchBookConsistencyTest` — see below                                                                                                                                                              |

The last one is the one that matters most, because a parser can decode every field
correctly and still build a wrong book: the hard part of ITCH is not the fields,
it is what the format leaves out.

`hyg-2019-12-30.itch50` is every frame in the sample belonging to **HYG** (the
iShares high-yield corporate bond ETF), extracted by stock locate, in file order,
**from the first byte of the day** — 8,898 frames: its Stock Directory entry, then
4,307 adds, 3,688 deletes, 384 replaces, 238 executes, 92 attributed adds, 80
cancels, 79 non-displayable trades and 29 executes with price. HYG was chosen by
survey, not by taste: of every symbol
whose extracted stream fits in a committable fixture, it has the most even spread
across all eight types.

Replayed through `OrderBook`, that stream produces a book that matches — level for
level, on both sides, all 203 levels — one computed independently by
`scripts/itch-golden.py` with its own order index and its own two sides. And
because the stream starts at the first byte of the day, the book opens empty and
`unmatchedReductions()` is **zero**: every one of the 4,419 reductions found an
order this parser itself had added, at the price and on the side it had
reconstructed. There is no unattributed pool for a mis-enriched event to hide in.

---

## 11. The LOBSTER cross-check that is not possible

The obvious strongest test would be to parse an ITCH day, parse the LOBSTER
extract of the same symbol on the same day, and assert the two books agree. That
is not obtainable.

NASDAQ publishes 15 TotalView-ITCH 5.0 sample days, and the earliest is
**2018-01-30**. LOBSTER's free sample is **2012-06-21**, and the 5.0 protocol did
not exist then. The two sets do not overlap, by six years. That was read off
NASDAQ's own directory listing at `https://emi.nasdaq.com/ITCH/Nasdaq ITCH/`
rather than assumed — and the first reading of it here was wrong by nine months,
which is the argument for reading a listing instead of recalling one.

So the fallback the task itself specifies applies: internal consistency
invariants, plus hand-verified field values for the first 100 messages of each
type — both above, plus the independently computed book in §10, which is stronger
than either.

---

## 12. Known limits

- **One mapping, so 2 GB.** `MappedItchFile` maps the whole file in a single
  `FileChannel.map`, which is bounded by `Integer.MAX_VALUE`. A full ITCH day is
  about 12 GB. It **refuses** a larger file rather than silently reading a prefix
  and calling it the file — spanning one means a list of mappings joined at frame
  boundaries, which is a real change and is not pretended to be here.
- **Cross trades (`Q`) are not decoded.** §4.
- **No `MPID` decoding.** `F` carries a 4-byte market participant identifier; it is
  read as an integer and not resolved to a name.
- **`P` order references are assumed non-zero-conflicting.** Order reference `0` is
  the order index's empty-slot marker. Verified true for `P` in this sample; a feed
  that put a real order under reference `0` would break it.
- **The sample is a prefix.** 03:04 to 09:46 — the administrative preamble, the
  pre-market, the open and sixteen minutes of continuous trading. Everything above
  is verified against that range and not against a full session.

---

## Provenance

`scripts/fetch-itch.sh` fetches a **byte-range prefix** of
`https://emi.nasdaq.com/ITCH/Nasdaq%20ITCH/12302019.NASDAQ_ITCH50.gz`, the
smallest full-day archive NASDAQ publishes (3.5 GB compressed, ~12 GB raw).

A prefix, because nothing here needs a whole session — the parser is exercised by
message _variety_, not message count — and because `AGENTS.md` §2 keeps bulk
captures out of git. gzip is a stream, so the first N bytes of the archive
decompress to the first M bytes of the original; the result is truncated
mid-message and the script cuts back to the last complete frame, so what lands on
disk is a valid, self-terminating ITCH byte stream.

That makes it deterministic and therefore pinnable:

| File                | Bytes       | SHA-256                                                            |
| ------------------- | ----------- | ------------------------------------------------------------------ |
| `2019-12-30.itch50` | 821,362,684 | `1f210929b9e56fe1c6c5bc1e916445006e327782564698fab02b572f85dc65db` |

Sized deliberately. 48 MiB was the first attempt and was not enough: it stopped at
08:59 and contained **no `C` messages at all** — an execution at a price other
than the order's display price is rare before the open — so a whole message type
would have gone unexercised against real data. 320 MiB reaches 09:46 and contains
every type.

Confidence in these bytes does not rest on the digest alone:

1. The file is served directly by NASDAQ, not by a mirror.
2. Structure matches the specification exactly: every frame's length equals the
   documented length for its type, across all 25,740,641 of them, with no
   exceptions and no leftover bytes at the end (§1).
3. Timestamps land where NASDAQ's own session boundaries are, and never go
   backwards. The file runs 03:04:32.057543747 to 09:46:51.461281219 with **zero**
   backward steps across all 25,740,641 frames, and the `S` system event for
   "start of system hours" sits at 04:00:00.000198 — NASDAQ's pre-market open, to
   the microsecond. A decoder with the sign-extension bug of §3 could not have
   produced any of that.
4. Prices are recognisable. The first Add Order in the file is ARGX at $160.58,
   and HYG closes the extracted window at $87.85 / $87.86 — both correct for those
   instruments at the end of 2019.

The two committed fixtures under
`services/engine/src/test/resources/golden/itch/` are cut from this file by
`scripts/itch-golden.py`. Regenerating them is a deliberate act (`AGENTS.md` §2):
if the output changes, either the sample changed — it cannot — or a field offset
changed, and the commit body has to say which and why the old expectation was
wrong.
