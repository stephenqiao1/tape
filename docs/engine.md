# The engine

How the book is reconstructed, how a seek avoids replaying the day, what goes over
the wire, and why the viewer keeps 120fps while the server sends twenty frames a
second.

Split out of the README so that page can be read in ninety seconds. Nothing here
was rewritten in the move -- every number below was measured before it was written
down, and [perf.md](perf.md) says on what.

## Order book

`dev.tape.engine.book` reconstructs the book from a message stream. It is pure —
no Spring, no I/O, no logging, no clock, no randomness — per [AGENTS.md](../AGENTS.md)
§1. Two price-ordered maps, an intrusive FIFO queue per level for price-time
priority, and a `long -> order` index so cancels and executions resolve in O(1).

### Throughput

```
4,221,119 ± 373,788 messages/sec   (single-threaded)
```

A full trading day — 400,391 messages — replays in about **95 ms**.

Measured with `./gradlew jmh` on an Apple M4 Pro, JDK 21.0.12, 1 fork, 5 warmup
and 10 measured iterations. Parsing is excluded (both files are decoded once in
setup); the timed loop is `apply` plus the snapshot re-anchoring described below,
so it is a floor for `apply` alone rather than a ceiling. Re-run it yourself
before trusting it on other hardware.

### What can and cannot be reconstructed

A level-10 LOBSTER extract is a **windowed** view, and its message file only
carries events inside that window. Measured over the full sample:

|                                                                      |                  |
| -------------------------------------------------------------------- | ---------------- |
| transitions where the change is fully explained by its message       | 189,448          |
| transitions changing only the **deepest** visible level, unexplained | 210,942 (52.68%) |
| transitions with an unexplained change **inside** the window         | **0**            |

So the 10th level is not reconstructible from this feed by anyone, and the nine
above it are reconstructible exactly. The golden test replays every message and
compares the top **9** against LOBSTER's own orderbook file after each one —
400,391 comparisons, zero divergences — re-anchoring only the window edge, which
is precisely the information the message stream cannot carry. See
[data-format.md](data-format.md) §10.

## Seeking

Scrubbing to an arbitrary point must not replay the day. A snapshot every N
messages (default 10,000) bounds a seek to "restore the nearest snapshot, replay
the gap".

```
seek latency, 50 random timestamps across the session
  p50  9.78 ms
  p99 17.29 ms
  max 17.29 ms
  mean 4,875 messages replayed per seek
```

```
ingest, 400,391 messages
  COPY      1.12 s   (358,908 rows/sec)
  snapshots 0.50 s   (41 written, 8,204 bytes total, ~200 bytes each)
```

Measured on an Apple M4 Pro against `timescale/timescaledb-ha:pg16` in
Testcontainers. Correctness is not sampled: `SeekServiceSmallSessionTest` seeks to
**every** message of the golden slice and compares against a full replay, and the
full-session test does the same at 50 random timestamps. Both compare encoded book
images byte for byte, and the reference replay is driven from the CSVs rather than
the database, so a store that dropped rows could not corrupt both sides alike.

```sh
cd services/engine
./gradlew bootRun --args='--spring.profiles.active=load \
  --tape.load.messages=../../data/raw/nasdaq/AAPL/2012-06-21/AAPL_2012-06-21_34200000_57600000_message_10.csv \
  --tape.load.orderbook=../../data/raw/nasdaq/AAPL/2012-06-21/AAPL_2012-06-21_34200000_57600000_orderbook_10.csv \
  --tape.load.symbol=AAPL --tape.load.date=2012-06-21'
```

## Replay

A stored session streams over a WebSocket, with playback controlled over REST.
The full wire contract — every frame type, with a JSON example of each — is in
[protocol.md](protocol.md).

```sh
websocat 'ws://localhost:8080/ws/replay/AAPL/2012-06-21?speed=200&depth=5'
```

```json
{"type":"SNAPSHOT","frameSeq":1,"sessionTimestampNanos":34200004241176,"seq":1,"depth":5,"bids":[{"priceTicks":5853300,"shares":18}, ...],"asks":[...]}
{"type":"STATE","frameSeq":2,...,"sessionId":"c3c35312-...","state":"PLAYING","speed":200.0,...}
{"type":"DELTA","frameSeq":5,"sessionTimestampNanos":34214211457776,"seq":493,"messages":490,"changes":[...15 entries...]}
{"type":"TRADES","frameSeq":6,...,"omitted":0,"trades":[...]}
```

That `DELTA` is the whole design in one line: **490 messages coalesced into 15
level changes**. A tick emits one aggregated frame rather than one frame per
message — at 1000x a single 50 ms tick spans fifty seconds of session time, and a
frame per message would drown any client with states that were superseded before
they left the process.

Control uses the `sessionId` from the first `STATE` frame:

```sh
curl -X POST localhost:8080/api/replay/$SID/command \
  -H 'Content-Type: application/json' -d '{"command":"setSpeed","speed":500}'
curl -X POST localhost:8080/api/replay/$SID/command \
  -H 'Content-Type: application/json' -d '{"command":"seek","timestampNanos":55800000000000}'
```

Commands are `play`, `pause`, `seek`, `setSpeed` and `step`. They return `202`:
the replay is single-writer and a command is applied by its own tick thread, so
the authoritative result arrives as a `STATE` frame on the socket.

**The clock is a port.** `dev.tape.engine.replay` reads time through
`dev.tape.engine.port.Clock`, and `System.nanoTime()` appears in exactly one
production class, `SystemClock`. That is what lets `ReplaySessionTest` assert that
sixty seconds of session time at 10x produces **exactly 249 frames** — 1 snapshot,
120 deltas, 120 trades and 8 states — in a test that takes no wall-clock time at
all and has no timeouts in it.

**Backpressure drops, it never buffers.** Each connection has a bounded frame
queue; when it fills, the queue is emptied, the count is logged and reported in
`droppedFrames`, and the replay's next frame is a full `SNAPSHOT` rather than a
delta onto a book the client no longer has. A gap in `frameSeq` is the signal, and
it is deliberately visible. `BufferedFrameSinkTest` offers 100,000 frames to a
client that never reads and asserts the queue never holds more than its capacity.

Schema lives in Flyway migrations under `services/engine/src/main/resources/db`.
Flyway Community has no `undo`, so each migration ships a hand-written counterpart
in `db/undo` and a test proves the pair round-trips against a real database. The
snapshot encoding is specified in
[snapshot-format.md](snapshot-format.md).

**Persistence tests need Docker.** They run the same TimescaleDB image as
`infra/docker-compose.yml`; there is no H2 fallback, because hypertables and
compression policies do not exist there.

## Web

```sh
pnpm install         # from the repo root
pnpm dev             # vite dev server on :5173
pnpm test            # vitest
pnpm lint            # eslint + prettier --check
pnpm build           # tsc -b && vite build
pnpm format          # prettier --write
```

The viewer is a transport bar, a level 2 ladder and a time-and-sales tape. Start
the engine, then open `http://localhost:5173`. Query parameters pick the session
and how to open it:

```
http://localhost:5173/?symbol=AAPL&date=2012-06-21&speed=1000&autoplay=true&depth=10
```

**Market data does not live in React.** The book and the tape are mutable objects
outside the component tree; Zustand holds only transport state. Frames mutate them
and set a flag, and a `requestAnimationFrame` loop drains whatever accumulated into
**one AG Grid transaction per grid per paint**. That decoupling is the whole
design: at 1000x the server sends twenty frames a second, each able to move every
level and carry five hundred prints, and twenty frames arriving between two paints
must cost one grid update rather than twenty.

Measured at 1000x for five minutes — about 4 million messages, 12,800–17,600
messages/sec:

```
fps min/p50/max   119.1 / 119.9 / 120.2   (steady state; the display is 120 Hz)
frames > 33.4ms   2
heap drift        flat: +0.04, -0.68, +0.35 MB/min across three runs
frames dropped    0 server-side
```

Every accumulating structure is bounded: the tape is a preallocated 5,000-entry
ring, the book is capped at the server's depth, and a delta transaction cannot
exceed `4 × depth` entries. See [perf.md](perf.md) for the method, the
seek cost, and the three bugs the profiling run found that the unit tests could
not — including a CORS gap that left every transport control silently dead in a
real browser while the WebSocket streamed perfectly.

The wire types in `apps/web/src/lib/protocol.ts` are hand-written against
[protocol.md](protocol.md), and `protocol.test.ts` parses the document's
own examples verbatim — so a field renamed on one side fails the build on the other.

**A dropped connection does not lose your place.** The socket reconnects with
exponential backoff and equal jitter, and because one connection is one replay, the
reconnect gets a _new_ replay that would otherwise open at 09:30 at the speed in
the URL. `ReplayResumer` remembers the position, speed and playback state at the
drop and restores them the moment the new replay announces its id in a STATE frame.
Verified against a real engine restart mid-playback: killed at 15:34:48 running at
100x, back at 15:36:02 still at 100x and still playing, rather than at the opening
bell at 1x.

Separately, a gap in `frameSeq` means the server discarded frames this client was
too slow to read. The client marks the book stale, the transport bar says so, and
the state clears when the resynchronising SNAPSHOT lands.

> The **Orders** column renders `—`. The protocol does not carry an order count:
> `BookLevel` on the wire is `{ priceTicks, shares }`, because the engine's
> `BookSnapshot` aggregates each level to a single size. The column is wired to a
> nullable field ready for the day the wire format carries one; inventing a number
> for a trading screen was the wrong alternative.
