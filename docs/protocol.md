# Replay protocol

The wire contract between the replay engine and a viewer: what
`/ws/replay/{symbol}/{date}` sends, and what `POST /api/replay/{sessionId}/command`
accepts.

Written and read by `dev.tape.engine.replay` (the frames) and
`dev.tape.engine.adapter.JsonFrameCodec` (the encoding). Every example below is
asserted byte for byte in `JsonFrameCodecTest`, so a field renamed without
updating this document fails the build.

---

## 1. Connecting

```
ws://host:8080/ws/replay/{symbol}/{date}
```

`{date}` is the trading date, ISO `yyyy-mm-dd`. The session must already have been
ingested; a symbol and date that were never loaded get the connection closed
rather than an empty book, because "no data" and "a day on which nothing traded"
are different answers and only one of them is true.

| Query parameter | Default | Meaning                                                      |
| --------------- | ------- | ------------------------------------------------------------ |
| `speed`         | `1`     | Session seconds per wall-clock second. `0.1` to `1000`.      |
| `depth`         | `10`    | Book levels per side, 1 to 50.                               |
| `autoplay`      | `true`  | Start playing immediately rather than waiting for a command. |

`autoplay` defaults to true so that pointing `websocat` at the endpoint shows a
session running rather than one snapshot and silence. A UI that wants to open
paused passes `autoplay=false`.

```sh
websocat 'ws://localhost:8080/ws/replay/AAPL/2012-06-21?speed=50&depth=10'
```

> Do **not** add websocat's `-U` (receive-only) flag. It shuts down the client's
> write half, and a bare TCP FIN is an abnormal closure under RFC 6455 — WebSocket
> has no half-close, only Close frames — so the server tears the replay down after
> the first two frames. Plain `websocat` is right; it holds the connection open
> because your terminal's stdin never reaches EOF. Piping something into it that
> ends, or redirecting stdin from `/dev/null`, has the same effect as `-U`.

One connection is one replay. There is no fan-out and no shared session: two
viewers of the same symbol get two independent replays, each with its own
position, speed and frame sequence.

### Closing

The server closes with a reason rather than dropping the socket:

| Close code              | Cause                                                                                                                   |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| 1000 `NORMAL`           | The replay ended, or the engine is shutting down.                                                                       |
| 1003 `NOT_ACCEPTABLE`   | The session was never ingested.                                                                                         |
| 1007 `BAD_DATA`         | The path or a query parameter is malformed — a bad date, a symbol that is not one, a speed outside the supported range. |
| 1011 `SERVER_ERROR`     | The replay failed — a book that would not reconcile, for instance.                                                      |
| 1013 `SERVICE_OVERLOAD` | The process is already running `max-replays` replays.                                                                   |

The reason string carries the detail, truncated to 100 characters (the protocol caps
it at 123 bytes).

There is no `ERROR` frame. A replay that cannot continue is a connection that is
over, and saying so in the close reason means a client cannot accidentally keep
rendering a book that stopped being correct.

### Inbound messages are ignored

Control is REST (§7). Anything a client sends on the socket is logged at debug
and discarded. One direction in one place beats two half-implemented ones.

---

## 2. Framing

Every frame is one WebSocket **text** message containing one JSON object. No
batching, no newline-delimited streams, no partial objects: one message is one
frame.

### The codec seam

The encoding is `dev.tape.engine.replay.FrameCodec`, and JSON is one
implementation of it. Everything upstream — the session, the coalescing, the
backpressure policy — deals in frame values and has no opinion about their
representation. Swapping in a binary codec is one bean, and a binary codec answers
`isText() == false`, at which point the same bytes go out as WebSocket **binary**
messages instead.

The codec is hand-written against the streaming API rather than derived by
reflection from the record shapes. That is deliberate: a wire format that is the
accidental shape of a Java record changes whenever someone renames a private
field.

---

## 3. What every frame carries

```json
{
  "type": "SNAPSHOT",
  "frameSeq": 1,
  "sessionTimestampNanos": 34200000000000
}
```

**`type`** — one of `SNAPSHOT`, `DELTA`, `TRADES`, `ALERT`, `STATE`. A client must
ignore a type it does not recognise rather than failing; that is what lets `ALERT`
ship before anything emits it.

**`frameSeq`** — position in _this connection's_ frame stream, starting at 1 and
**strictly increasing**. It is not a message sequence number and it does not reset
on a seek.

> **A gap in `frameSeq` means frames were discarded** because this client was not
> reading fast enough. It is the entire backpressure signal, and it is deliberately
> visible rather than hidden. A client that sees one knows its book is stale and
> knows a `SNAPSHOT` is on its way. See §6.

**`sessionTimestampNanos`** — where the replay stands in the trading session,
nanoseconds after midnight. This is **not** wall-clock time and bears no relation
to the client's own clock: at 100x it advances a hundred times faster, and after a
backward seek it goes **down** while `frameSeq` keeps going up.

The zone of that midnight is not stated by LOBSTER; see
[data-format.md](data-format.md) §4. Nothing here converts it to an instant.

### Units

Integers throughout. Prices are `priceTicks`, in units of 1/10000 of a dollar, so
`5853300` is $585.33. Sizes are whole shares. Times are nanoseconds. **No price or
size is ever a JSON float** — see `AGENTS.md` §4. The only floating-point field in
the protocol is `speed`, which is a ratio and not money.

---

## 4. Frame types

### SNAPSHOT — a full top-N book

Sent on connect, after every seek, and to resynchronise a client that fell behind.
A client may always replace its book wholesale with this and be exactly right,
which is what makes discarding deltas a safe way to shed load.

```json
{
  "type": "SNAPSHOT",
  "frameSeq": 1,
  "sessionTimestampNanos": 34200000000000,
  "seq": 1,
  "depth": 2,
  "bids": [
    { "priceTicks": 5853300, "shares": 100 },
    { "priceTicks": 5853200, "shares": 300 }
  ],
  "asks": [{ "priceTicks": 5853400, "shares": 200 }]
}
```

| Field   | Meaning                                                                   |
| ------- | ------------------------------------------------------------------------- |
| `seq`   | Sequence number of the last message applied. Position in the source file. |
| `depth` | Levels requested per side. The arrays may be shorter; never longer.       |
| `bids`  | Bid levels, best (highest) first.                                         |
| `asks`  | Ask levels, best (lowest) first.                                          |

Either array may be **empty**, and an empty side is written as `[]` rather than
omitted, so "no bids" is distinguishable from "the field is missing". There is no
padding and no sentinel price: LOBSTER's `±9999999999` filler levels are the
vendor's convention and are not invented here.

> A level-10 LOBSTER extract reconstructs only its top **9** levels exactly; the
> tenth is not derivable from the message stream by anyone. See
> [data-format.md](data-format.md) §10. The engine re-anchors that edge from the
> vendor's own orderbook file, so the deepest level in a depth-10 snapshot rests on
> the vendor's authority rather than on reconstruction.

### DELTA — coalesced level changes

Every top-N level that changed since the previous frame, **aggregated over the
tick**, not one frame per message. See §5.

```json
{
  "type": "DELTA",
  "frameSeq": 2,
  "sessionTimestampNanos": 34200500000000,
  "seq": 4812,
  "messages": 1204,
  "changes": [
    { "side": "BUY", "priceTicks": 5853300, "shares": 500 },
    { "side": "SELL", "priceTicks": 5853400, "shares": 0 }
  ]
}
```

| Field      | Meaning                                                                                                                             |
| ---------- | ----------------------------------------------------------------------------------------------------------------------------------- |
| `seq`      | Sequence number of the last message applied.                                                                                        |
| `messages` | How many messages were applied to produce this frame. Usually far more than the number of changes — that is the coalescing working. |
| `changes`  | Bids first, best price first, then asks. Never empty.                                                                               |

**`shares` is absolute, not incremental.** A client _sets_ the level to `shares`
rather than adding to it, so applying a delta twice leaves the same book as
applying it once.

**`shares: 0` means "this price is no longer in your view."** That is not
necessarily an emptied level: a level pushed out of the top N by better prices
arriving also leaves the window. For a client holding N levels the two are the
same thing, and that client is the only audience for this frame.

A tick in which no top-N level moved sends no DELTA frame at all.

Applying a frame's changes to the previous top-N view reproduces the engine's own
`snapshot(depth)` exactly. `StoredReplaySourceTest` asserts this against the real
committed LOBSTER slice: a client that only ever applied snapshots and deltas ends
up holding the same book as a straight reconstruction of the file.

### TRADES — the tape

Executions in this window, oldest first.

```json
{
  "type": "TRADES",
  "frameSeq": 3,
  "sessionTimestampNanos": 34200500000000,
  "omitted": 0,
  "trades": [
    {
      "seq": 4810,
      "timestampNanos": 34200499000000,
      "priceTicks": 5853300,
      "shares": 100,
      "aggressorSide": "SELL",
      "hidden": false
    },
    {
      "seq": 4811,
      "timestampNanos": 34200499500000,
      "priceTicks": 5853350,
      "shares": 50,
      "aggressorSide": "BUY",
      "hidden": true
    }
  ]
}
```

Each print carries its **own** `timestampNanos` — the message's, not the frame's,
so several prints in one frame keep their individual times.

> **`aggressorSide` is already flipped.** LOBSTER's direction column names the
> _resting_ order, and "execution of a sell (buy) limit order corresponds to a
> buyer (seller) initiated trade". This field is the side that **initiated** the
> trade, so signed trade flow is `aggressorSide == "BUY" ? +shares : -shares` with
> no further reasoning. This is the single most misread field in this data
> ([data-format.md](data-format.md) §6) and a client should not have to know that.

**`hidden: true`** marks an execution against a non-displayed order (LOBSTER type
5). Hidden executions move no visible level, so they appear here and **never** in a
DELTA. A client computing volume must count them; a client redrawing the book must
not.

**`omitted`** is how many prints were dropped to honour the per-frame cap
(`tape.replay.max-trades-per-frame`, default 500). Prints cannot be coalesced — two
trades at one price are two facts, not one superseding the other — so the frame is
capped instead. Past the cap the **most recent** prints are kept, because a
scrolling tape shows the present. It is never silently truncated; a client that
needs every print at 1000x should read the database, not a viewer socket.

A window with no executions sends no TRADES frame.

### ALERT — surveillance

```json
{
  "type": "ALERT",
  "frameSeq": 4,
  "sessionTimestampNanos": 34201000000000,
  "seq": 5003,
  "rule": "quote-stuffing",
  "severity": "WARNING",
  "summary": "412 messages in 50 ms"
}
```

> **Nothing emits this yet.** Surveillance is phase 7. The frame is encoded and
> documented now so that adding a detector later is a change to one package rather
> than a protocol break every connected client has to be redeployed for.

`severity` is `INFO`, `WARNING` or `CRITICAL`. `rule` is a stable machine-readable
identifier a client may key display behaviour off; `summary` is one human-readable
line and is **not** parseable.

What is deliberately absent is any structured description of what tripped. Layering
quote-stuffing evidence, spoofing evidence and marking-the-close evidence into one
shape before a single rule exists would be inventing a schema to fit rules nobody
has written.

### STATE — position, speed and throughput

Sent on connect, after every command, and every `state-interval-ticks` ticks
(default 20 — once a second at the default cadence) so a client with a quiet book
still knows the connection is alive.

```json
{
  "type": "STATE",
  "frameSeq": 5,
  "sessionTimestampNanos": 34201000000000,
  "sessionId": "8f14e45f-ea8f-4b47-9b2a-1c0f5d7e3a21",
  "symbol": "AAPL",
  "sessionDate": "2012-06-21",
  "state": "PLAYING",
  "speed": 10.0,
  "positionNanos": 34201000000000,
  "firstTimestampNanos": 34200000000000,
  "lastTimestampNanos": 57600000000000,
  "seq": 5003,
  "messagesReplayed": 5002,
  "messagesPerSecond": 1000,
  "droppedFrames": 0,
  "lagging": false,
  "tickIntervalNanos": 50000000,
  "depth": 10
}
```

| Field                                        | Meaning                                                                                                                                                                                                     |
| -------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `sessionId`                                  | The id to address in `POST /api/replay/{sessionId}/command`. Constant for the connection. **This is why the first STATE frame has to arrive before a client can control anything.**                         |
| `state`                                      | `STOPPED`, `PLAYING` or `PAUSED`.                                                                                                                                                                           |
| `speed`                                      | Session seconds per wall-clock second.                                                                                                                                                                      |
| `positionNanos`                              | Same as `sessionTimestampNanos`.                                                                                                                                                                            |
| `firstTimestampNanos` / `lastTimestampNanos` | The ends of a scrubber.                                                                                                                                                                                     |
| `seq`                                        | Sequence number of the last message applied.                                                                                                                                                                |
| `messagesReplayed`                           | Messages applied since the replay opened, across seeks. A work counter, not a position — seeking backwards does not decrease it.                                                                            |
| `messagesPerSecond`                          | Messages applied per second of **wall-clock** time, over the window since the previous STATE frame. The "is it keeping up" number: compare it against what `speed` implies. `0` until a window has elapsed. |
| `droppedFrames`                              | Frames discarded on this connection since it opened. Non-zero means the `frameSeq` stream has gaps and at least one resynchronising SNAPSHOT was sent.                                                      |
| `lagging`                                    | The last tick hit its per-tick message budget and could not reach the position the speed called for. The position is still exact; it is just behind.                                                        |
| `tickIntervalNanos` / `depth`                | The cadence and book depth, so a client can size its render loop without being told out of band.                                                                                                            |

`STOPPED` and `PAUSED` are distinct on purpose: a pause is a user's decision and
reaching the end of the session is not, and a UI draws them differently.

---

## 5. Coalescing

**One aggregated frame per tick, not one frame per message.** This is the load-bearing
property of the protocol at speed.

A tick is `tape.replay.tick-interval`, 50 ms by default — 20 frames a second, below
what a person perceives as lag and above what a browser usefully redraws. At 1000x a
single tick spans **fifty seconds of session time**. Emitting a frame per message
would send tens of thousands of frames in 50 ms, nearly all of them describing states
that were superseded before they left the process.

So a tick applies every message in its window and then emits **one** DELTA holding the
difference between the top-N book before and after: at most `4 × depth` entries,
however many messages went by. `ReplaySessionTest` asserts that 5,000 messages in one
tick at 1000x coalesce to a single frame with a single change.

The delta is computed by **diffing the rendered view**, not by accumulating per-message
changes. A windowed extract re-anchors its deepest visible level from information the
messages do not carry, so a delta assembled from messages alone would drift at exactly
that edge. A diff of the view cannot drift, because the view is what the client draws.

Trades are the exception: they cannot be coalesced, so they are capped and the cap is
reported (§4).

### The per-tick budget

`tape.replay.max-messages-per-tick` (default 50,000) bounds the work in one tick.
Without it, one tick at 1000x spanning a busy stretch would read an unbounded result
set and hold the tick thread for as long as it took.

When the budget binds, the replay advances as far as it got, sets `lagging: true`, and
**re-anchors** rather than trying to catch up. A replay that fell behind and then
sprinted would show a client time it never rendered.

---

## 6. Backpressure

A slow client is not allowed to become the server's memory problem.

Each connection has a bounded queue of `tape.replay.queue-capacity-frames` (default 256) between the tick thread and the socket. Writing to a socket blocks when the peer's
receive window is full; one tick thread serves every replay in the process, so the
write happens on the connection's own thread and the tick thread only enqueues.

**When the queue is full it is emptied.** Every queued frame plus the incoming one is
discarded and counted. Then:

1. The replay is asked to resynchronise.
2. Its **next frame is a full SNAPSHOT**, not a delta.
3. `droppedFrames` in the next STATE frame reports the running total.
4. The server logs the discard at `WARN` with the count.

Discarding rather than blocking is safe _only_ because of step 2. Everything discarded
described a book state that the snapshot supersedes — which is also why dropping the
_oldest_ frames would be pointless. There is no partial repair here, only a fresh start.

A paused replay still honours a pending resync: a client that fell behind and then
paused would otherwise hold a stale book until somebody pressed play, with no way to
know that is what it was looking at.

From the client's side the whole protocol is: **a gap in `frameSeq` means a SNAPSHOT is
coming; until it arrives, your book is stale.**

---

## 7. Control

```
POST /api/replay/{sessionId}/command
Content-Type: application/json
```

`{sessionId}` comes from the first STATE frame. A WebSocket is not addressable from an
HTTP request, so the replay is named on connect and control arrives later by that name.

| Command    | Body                                                 | Effect                                                   |
| ---------- | ---------------------------------------------------- | -------------------------------------------------------- |
| `play`     | `{"command":"play"}`                                 | Start or resume.                                         |
| `pause`    | `{"command":"pause"}`                                | Hold position.                                           |
| `seek`     | `{"command":"seek","timestampNanos":34200000000000}` | Jump. Clamped to the session's bounds. Emits a SNAPSHOT. |
| `setSpeed` | `{"command":"setSpeed","speed":25.5}`                | Change rate, from the current position. `0.1`–`1000`.    |
| `step`     | `{"command":"step","messages":10}`                   | Apply exactly N messages, ignoring the clock, and pause. |

The command name is case-insensitive. A missing argument is an error, not a default:
`{"command":"seek"}` is a 400, because "seek to the open" and "seek, but I forgot to
say where" are different requests.

`seek` clamps rather than failing — a scrubber dragged off the end means "the end" —
but `setSpeed` **rejects** an out-of-range value rather than clamping. A client that
asked for 5000x and silently got 1000x would draw a scrubber that never matches.

`step` is the one command whose unit is messages rather than time, because "advance
5 ms" is meaningless when the interesting five messages share a timestamp.

### Responses

| Status | Meaning                                                                         |
| ------ | ------------------------------------------------------------------------------- |
| 202    | Queued. Body is the replay's state at the moment of acceptance.                 |
| 400    | Unknown command, or a missing or out-of-range argument.                         |
| 404    | No such replay — never opened, or its connection has closed.                    |
| 429    | The replay's command queue is full: it is being commanded faster than it ticks. |

**202, not 200.** A command is applied by the replay's own tick thread — the session is
single-writer and an HTTP thread does not reach into it. So the response carries the
state as it was when the command was accepted, and **the authoritative result arrives
moments later as a STATE frame on the socket**. Pretending otherwise would mean either
blocking the caller for up to a tick or lying about what has already happened.

The 429 is deliberate: the alternative is an unbounded queue of stale scrubber
positions.

```
GET /api/replay/{sessionId}
```

The current state, for a caller not reading the socket. Same body as the 202 above, and
the same fields as a STATE frame minus the frame envelope.

---

## 8. Configuration

All under `tape.replay` in `application.yml`.

| Property                | Default                 | Notes                                                                                                |
| ----------------------- | ----------------------- | ---------------------------------------------------------------------------------------------------- |
| `tick-interval`         | `50ms`                  | The coalescing window.                                                                               |
| `depth`                 | `10`                    | Book levels per side.                                                                                |
| `max-messages-per-tick` | `50000`                 | Per-tick work budget.                                                                                |
| `max-trades-per-frame`  | `500`                   | Prints per TRADES frame.                                                                             |
| `state-interval-ticks`  | `20`                    | Ticks between unsolicited STATE frames.                                                              |
| `queue-capacity-frames` | `256`                   | Per-connection buffer before frames drop.                                                            |
| `max-replays`           | `64`                    | Hard ceiling on concurrent replays.                                                                  |
| `tick-threads`          | `0` (one per processor) | Pool shared by every replay's tick.                                                                  |
| `allowed-origins`       | `http://localhost:5173` | Browser origins permitted to open a socket. Non-browser clients send no `Origin` and are unaffected. |

---

## 9. Not in this version

- **Binary framing.** The seam is `FrameCodec` and the handshake already names the
  codec; nothing else needs to change on the server.
- **Anything emitting ALERT.** Phase 7.
- **Multiple viewers on one replay.** One connection is one replay today.
- **Authentication.** There is none. Do not expose this endpoint publicly.
