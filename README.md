# tape

**Replay a trading day's order book message by message, and see the market-abuse patterns a
regulator would ask you to explain.**

![tape: a layering alert selected, the book replaying at 1x](docs/media/tape-demo.gif)

<sub>Real recording of the real stack — 400,391 AAPL messages, a live layering alert, the ladder
flashing as sizes change. Full two-minute walkthrough: [docs/media/tape-demo.mp4](docs/media/tape-demo.mp4).
Reproduce it with `pnpm demo`.</sub>

---

## The numbers

|                         |                                                                                                     |
| ----------------------- | --------------------------------------------------------------------------------------------------- |
| Parse, binary ITCH 5.0  | **100,280,207 msg/sec**, **0 bytes allocated per message**                                          |
| Parse, LOBSTER CSV      | 7,512,297 rows/sec, 189.7 bytes/row                                                                 |
| Book reconstruction     | **4,221,119 msg/sec** — a full trading day in ~95 ms                                                |
| Ingest to TimescaleDB   | 358,908 rows/sec (400,391 messages in 1.12 s)                                                       |
| Seek to any timestamp   | **p50 9.78 ms, p99 17.29 ms** — never replays the day                                               |
| Viewer at 1000x         | **119.1 / 119.9 / 120.2 fps** min/p50/max, 12,800–17,600 msg/sec, 0 frames dropped                  |
| Reconstruction accuracy | **400,391 comparisons against the vendor's own book, 0 divergences**                                |
| Alerts, full day        | **80** — layering 9, spoofing 26, quote-stuffing 13, momentum-ignition 32, marking-the-close 0      |
| LLM narratives          | **$0.00158 per alert**; $0.126 for the day against $0.363 all-frontier — **65.2% saved by routing** |

Every figure is reproducible from this repository, on your hardware, with a command in
[docs/running.md](docs/running.md). Method and machine for each: [docs/perf.md](docs/perf.md),
[docs/itch-format.md](docs/itch-format.md) §9, [docs/detectors/calibration.md](docs/detectors/calibration.md),
[docs/ai-architecture.md](docs/ai-architecture.md).

---

## The problem

Market abuse is not visible in a trade print. Layering, spoofing and quote stuffing are patterns in
the **order book over time** — orders placed to be seen and cancelled before they trade. By the time
an event reaches a trade feed, the evidence has already been deleted.

So a surveillance system has to reconstruct the book from the raw message stream, and it has to be
able to put a human back at any microsecond of the day to look at it.

**Why replay is the right shape, and not a batch score:**

- **An alert nobody can inspect is an alert nobody will act on.** A score says "layering, 0.87". A
  replay shows four bid orders stacking at worsening prices, trades landing against them, and three
  of the four withdrawn — and the reviewer decides. Clicking an alert here seeks to 500 ms _before_
  the pattern and pauses, because at any speed above 1x it would be over before it could be watched.
- **A finding has to be defensible months later.** Same input bytes, same output book, on any
  machine, at any time. That is the one rule the whole repository is built around
  ([AGENTS.md](AGENTS.md)), and it is why the book core is pure — no clock, no randomness, no I/O.
- **Every detector here has a legitimate twin.** A market maker repricing a ladder _is_ the shape of
  layering. The only thing that separates them is a human looking at the book, which is what this
  builds the path to.

---

## Architecture

```mermaid
flowchart LR
  subgraph ingest["ingest — impure edge"]
    L["LOBSTER CSV"]
    I["binary ITCH 5.0<br/>zero-copy, zero-alloc"]
    L --> MS
    I --> MS
    MS["MessageSource<br/><i>cursor, not iterator</i>"]
  end

  subgraph core["book core — pure"]
    OB["OrderBook<br/><i>no clock · no I/O · no randomness</i>"]
    D["5 detectors<br/><i>layering · spoofing · stuffing<br/>ignition · marking-the-close</i>"]
  end

  subgraph store["store"]
    TS[("TimescaleDB<br/>messages · snapshots · alerts")]
  end

  subgraph edge["serve"]
    RP["replay engine<br/><i>Clock is a port</i>"]
    NR["narrator<br/><i>router: cheap ↔ frontier</i>"]
    WS(["WebSocket<br/>SNAPSHOT · DELTA · TRADES"])
    API(["REST control<br/>play · pause · seek · speed"])
  end

  W["React viewer<br/><i>ladder · tape · alerts · cost</i>"]

  MS --> OB --> TS
  OB --> D --> TS
  TS --> RP --> WS --> W
  TS --> NR --> TS
  API --> RP
  W --> API

  classDef pure fill:#0f2e1f,stroke:#2f9e63,color:#d8f5e4
  classDef impure fill:#1a1f2e,stroke:#4a6ea8,color:#dbe6f7
  class OB,D pure
  class L,I,MS,RP,NR,WS,API,W,TS impure
```

Dependencies point inward only: `api` → `adapter` → `port` → `model` → `book`. The green boxes
compile if Spring is deleted from the build. Detail: [docs/architecture.md](docs/architecture.md),
[docs/engine.md](docs/engine.md).

---

## Quickstart

Needs **Docker**, **JDK 21**, **Node 20+ with pnpm**. Nothing else — the Gradle wrapper is
committed.

```sh
git clone https://github.com/stephenqiao1/tape && cd tape
pnpm install
./scripts/fetch-data.sh     # ~110 MB, SHA-256 verified before anything is written
./scripts/stack.sh up       # builds, starts 4 containers, ingests, scans for alerts
```

Then open **<http://localhost:5173>**.

`stack.sh up` takes a few minutes on a cold machine: it builds the jar and the bundle, starts
TimescaleDB, ingests 400,391 messages, runs the detector pass, and waits until the session is
actually queryable. It prints the URLs when it is done.

```sh
./scripts/stack.sh down     # stop, keep the ingested session
./scripts/stack.sh clean    # stop and delete the volume
```

**Port 5432 already taken?** Very common. `POSTGRES_PORT=5442 ./scripts/stack.sh up`.

Everything else — running the engine from Gradle, the ITCH sample, benchmarks, the e2e and load
suites, observability — is in [docs/running.md](docs/running.md).

---

## What the tests actually prove

The claim is reproduction, so the tests are built to be able to _fail_:

**The book is checked against the vendor's own reconstruction, not against itself.** LOBSTER ships
an `orderbook` file alongside the `message` file. The golden test replays all 400,391 messages and
compares the top 9 levels against that file after **every single one** — 400,391 comparisons, zero
divergences. A fixture generated from this engine's output would pass however wrong the engine was;
this one cannot.

**It proves exactly nine levels, and says so.** A level-10 extract is a _windowed_ view: its message
file carries no events for orders outside the window, so the 10th level is not reconstructible by
anyone from this feed. Measured over the full sample — 189,448 transitions fully explained by their
message, 210,942 changing only the deepest visible level, and **0 unexplained changes inside the
window**. The test re-anchors the window edge and nothing else.

**The browser suite asserts against the vendor file too.** `e2e/fixtures/golden-book.json` is
derived from LOBSTER's orderbook file by a script, not from anything this repository computed.

**The ITCH parser is checked against an independent decoder.** Every field of the first 100 messages
of all nine handled types is asserted against a Python decoder written from the same specification
sharing no code with the Java one. A whole symbol's day then replays into the book and matches a
book that decoder built independently — all 203 price levels, both sides — with **zero** reductions
failing to find the order the parser said was there.

**Zero allocation is measured in bytes**, not asserted in a comment: HotSpot's thread allocation
counter, plus JMH `-prof gc` over the real 821 MB file.

The suite that must pass before any push:

```sh
cd services/engine && ./gradlew build   # compiles, spotless, tests
pnpm lint && pnpm test && pnpm build    # from the repo root
```

CI runs six independent jobs in parallel, including the full compose stack with the browser and
load suites, in under ten minutes.

---

## Limitations

Read this section before drawing conclusions from anything above.

### The detector thresholds are not calibrated against any regulatory standard

They were tuned to produce a **reviewable queue on one day of one symbol** — 80 alerts, about
twelve an hour. That is the only criterion they were fitted to. No threshold here is derived from
MAR, MiFID II RTS 22, FINRA guidance, or any exchange rulebook, and none has been validated against
a labelled set of known manipulation. A real deployment would recalibrate per venue, per symbol,
per liquidity regime, and would need a compliance function to sign the thresholds off.
[docs/detectors/calibration.md](docs/detectors/calibration.md) shows every threshold sweep and what
it cost.

### These detectors do not identify manipulation

They identify **shapes** manipulation tends to leave. Every one has a legitimate twin:

| Detector          | Dominant false positive                                                                                                                                                                                                  |
| ----------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| layering          | **Market maker ladder repricing.** Cancel five, place five, one tick over. If a trade lands mid-cycle the shape is indistinguishable. There is no way to separate it without participant attribution.                    |
| spoofing          | **Cancel-and-replace.** A 500-share bid stepping 585.14 → 585.19 produced four "spoofs" describing one ordinary reprice. Suppressed by a replacement test (138 → 26 alerts), not eliminated. Also iceberg replenishment. |
| quote-stuffing    | A market maker legitimately chasing a moving price generates exactly this pattern.                                                                                                                                       |
| momentum-ignition | Aggression followed by reversal _is_ what a market does; it is not evidence anybody was exiting.                                                                                                                         |
| marking-the-close | **The least specific by some distance.** Every legitimate closing-auction hedge fires it. It produced 0 alerts on the sample day, which is not the same as being right.                                                  |

Full analysis per detector: [docs/detectors/](docs/detectors/).

### There is no participant identifier

LOBSTER carries none, and even Order ID's uniqueness scope is unstated by the vendor. So a "stack"
of four orders may be four unrelated traders who each placed one, and the "unstack" four unrelated
cancellations. Real surveillance runs on account-attributed data; this runs on anonymous flow, which
puts a ceiling on what any of these alerts can claim.

### Single symbol, single day, single venue

Everything is validated on **AAPL, 2012-06-21, NASDAQ**. The ITCH parser is separately validated on
one symbol of one 2019 session. There is no cross-venue view and no NBBO context — an order that
looks like a spoof here may be one leg of a legitimate strategy on another venue, and this system
cannot see that.

### The LLM narratives are explanations, not evidence

They restate the numeric evidence a detector already recorded. They are cached, cost-tracked, and
they never gate an alert: alerts and their evidence exist and are complete whether or not a
narrative was ever generated. Do not treat the prose as a finding.

### Smaller things, named rather than hidden

- **A single `FileChannel.map` caps ITCH at 2 GB.** A full ITCH day is ~12 GB. The reader refuses a
  larger file rather than silently reading a prefix.
- **No authentication.** WebSocket origin validation and per-IP rate limits on the control
  endpoints, but no authn/authz — this is a demo stack, not a deployment.
  [docs/security.md](docs/security.md) lists what was checked.
- **The alert markers on the scrubber have unreachable tooltips.** They are `aria-hidden`
  decorations behind a native range input, so their `title` never fires. Found while recording the
  demo; not yet fixed.
- **The Orders column renders `—`.** The wire format carries `{priceTicks, shares}` per level and no
  order count. The column is wired to a nullable field rather than showing an invented number.
- **Cross trades (ITCH `Q`) are not decoded.** They do not move a displayed book, but a trade tape
  would need them.

---

## Documentation

|                                                    |                                                                                              |
| -------------------------------------------------- | -------------------------------------------------------------------------------------------- |
| [AGENTS.md](AGENTS.md)                             | The contract: purity rule, test policy, review checklist. **Read before changing anything.** |
| [docs/architecture.md](docs/architecture.md)       | Why the core is pure and what that costs                                                     |
| [docs/engine.md](docs/engine.md)                   | Book reconstruction, seeking, the replay protocol, the viewer's render path                  |
| [docs/running.md](docs/running.md)                 | Every command                                                                                |
| [docs/data-format.md](docs/data-format.md)         | LOBSTER, field by field, with provenance                                                     |
| [docs/itch-format.md](docs/itch-format.md)         | NASDAQ TotalView-ITCH 5.0, and the 48-bit timestamp                                          |
| [docs/protocol.md](docs/protocol.md)               | The WebSocket wire contract                                                                  |
| [docs/detectors/](docs/detectors/)                 | One document per detector, each with its false positives                                     |
| [docs/ai-architecture.md](docs/ai-architecture.md) | The narrative layer, the router, and the cost model                                          |
| [docs/ai-development.md](docs/ai-development.md)   | How this was built with agents, and what review caught                                       |
| [docs/perf.md](docs/perf.md)                       | Viewer performance: method, numbers, and the bugs profiling found                            |
| [docs/security.md](docs/security.md)               | What was checked and what was found                                                          |

## Licence and data

Code is this repository's own. The market data is **not** redistributed here — `data/` is
gitignored and the fetch scripts pull from the vendor with checksum verification. The committed
golden fixtures are small slices retained for testing.
