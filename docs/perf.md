# Viewer performance

The client has one hard requirement: **sustained 60fps at 1000x with no memory
growth over five minutes**. This is how that was measured, what the numbers are,
and which design decisions are load-bearing rather than incidental.

## The gate

|                     | Steady state              | Including seeks       |
| ------------------- | ------------------------- | --------------------- |
| fps min / p50 / max | **119.1 / 119.9 / 120.2** | 105.2 / 119.7 / 120.2 |
| frames over 33.4 ms | **2**                     | 26                    |
| worst frame         | 83 ms                     | 573 ms                |

Five minutes at 1000x, ten complete replays of the AAPL 2012-06-21 session —
**about 4 million messages**, 12,800–17,600 messages/sec sustained. The display is
120 Hz, so 119.9 is the ceiling, not a coincidence: the client is idle-waiting for
paint, not racing it.

Heap, sampled after a forced GC so the number is retained memory rather than
wherever the sawtooth happened to be:

```
run 1   +0.04 MB/min      run 2   -0.68 MB/min      run 3   +0.35 MB/min
```

The sign flips between runs and the range stays inside 14.4–21.6 MB. That is GC
noise around a flat line, not growth. A leak at this message rate would not be
subtle — 4 million messages through a leaking path would be hundreds of megabytes.

Server-side, `grep "client is behind"` on the engine log over the whole run:
**zero**. The client was never the slow consumer, so the frame rate above is the
cost of rendering everything the server sent, not the cost of rendering what
survived being dropped.

### Method

`--headless=new` Chrome driven over the DevTools Protocol. No new dependency:
Node 22 has a global `WebSocket`, and the alternative was adding Playwright and
roughly a gigabyte of browsers to a repository that is careful about what it takes
on. A `requestAnimationFrame` counter in the page records both the frame count and
the interval between frames, because an average hides exactly the stalls a person
notices.

Two things the harness has to get right or the measurement is worthless:

- **Keep the replay running.** At 1000x a 6.5-hour session finishes in 23 seconds
  of wall time. A naive five-minute run spends four and a half minutes measuring an
  idle page — the first attempt here reported a flawless 120fps while the clock sat
  at `15:59:59.913` and the state read `STOPPED`. The harness now watches the
  transport readout and, when the session ends, scrubs back to the open and presses
  play through the real controls.
- **Collect garbage before reading the heap.** Otherwise the sample lands wherever
  the sawtooth was, which swings 6 MB between adjacent reads and swamps the slow
  drift a leak actually looks like.

## What the frame rate rests on

### Market data does not live in React

The book and the tape are mutable objects in `store/market-feed.ts`, outside React
entirely. Zustand holds only transport state — playback, speed, position,
throughput — which changes at most sixty times a second and usually once.

At 1000x the server emits twenty frames a second, each able to move every level and
carry five hundred prints. Putting that in React state would mean a store write, a
subscription notification and a reconciliation pass per frame, to redraw a grid AG
Grid can update directly through a transaction. The component tree is rendered once
and then essentially never again.

### The network rate and the paint rate are decoupled

`onFrame` does the least it can: mutate a book, push into a ring, set a flag. A
`requestAnimationFrame` loop drains whatever accumulated into **one transaction per
grid per paint**.

That is what makes the 1000x case work at all. Twenty frames arriving between two
paints cost one grid update, not twenty — `market-feed.test.ts` asserts exactly
that, applying twenty deltas and checking that only the final size reaches the grid.
The nineteen intermediate values were superseded before anything could paint them,
so drawing them would have been work performed for nobody.

It also means a backgrounded tab, which gets no animation frames at all, does no
grid work — and is why every buffer below is bounded rather than merely small in
the common case.

### One price-descending sort holds the ladder together

Rows are keyed by price and the price column sorts descending. That alone keeps
asks above bids with the touch in the middle, because the engine refuses to produce
a crossed book — every ask is above every bid, so the concatenation is a single
descending sequence. Arbitrary transactions land in the right place with no index
arithmetic on the client.

Keying by price rather than by ladder position is also what makes the flash mean
"the size at this price changed" instead of "row 7 now shows a different price".

### Everything that accumulates has a bound

| Structure         | Bound             | Enforced by                                        |
| ----------------- | ----------------- | -------------------------------------------------- |
| Tape ring         | 5,000 prints      | preallocated `RingBuffer`, overwrites oldest       |
| Tape grid rows    | 5,000             | mirrors the ring; verified at 100,000 px of scroll |
| Book              | `depth` per side  | server sends top-N; `rows()` caps anyway           |
| Delta transaction | 4 × depth entries | diff of two top-N views                            |
| Evicted-row list  | tape capacity     | past that, a reset replaces the diff               |

The ring is preallocated and never allocates again. An array with `push`/`shift`
would satisfy the cap but not the cost: `shift` is O(n) and would move 5,000
elements ten thousand times a second.

`market-feed.test.ts` pushes 100,000 prints through a 100-deep buffer and asserts
the length is still 100; `ring-buffer.test.ts` does 10,000 through a 4-deep one.

### Trade prints are not copied

The `TradePrint` objects the parser produces are handed to AG Grid as rows
unchanged, keyed by their message `seq` via `getRowId`. At ten thousand prints a
second an extra wrapper object per row would be ten thousand allocations a second
bought for nothing.

## Known cost: seeking discards the tape

Every stall in the table above is in a seek window. A backward seek clears the tape
— it has to, because the replay re-sends messages with `seq` values the tape has
already used as row ids, and AG Grid would be handed a duplicate — and at 1000x the
next flush immediately refills it. Removing 5,000 rows and inserting 5,000 more in
quick succession is where the 573 ms comes from.

This is a deliberate user action rather than something happening on its own, and it
is bounded and self-correcting. It is left as it is because the alternative —
namespacing row ids by a generation counter so the tape survives a rewind — would
leave 15:59 prints sitting above 09:30 prints after a seek to the open, which is a
worse answer than a pause.

The harness exaggerates it: looping a finite session means a seek every twenty
seconds, which is not how anyone uses a viewer. The steady-state column is the one
that describes normal operation.

## Bugs the profiling run found

Neither was reachable from the unit tests, which is the argument for the gate.

**Every transport control was dead in a real browser.** The viewer is served from
:5173 and the engine from :8080, so each `POST /api/replay/{id}/command` is a
cross-origin JSON request and therefore a preflight — which the engine answered
`403 Invalid CORS request`. Play, pause, seek and speed all silently did nothing.
The WebSocket was unaffected and always had been: a handshake is not subject to
CORS, it carries an `Origin` header the server checks itself. Frames streamed
perfectly while no command ever arrived, which is precisely why nothing else caught
it. Fixed by `ApiCorsConfig`, reusing the same allow-list that already gates the
socket so the two cannot drift apart.

**The tape's hidden-execution column rendered interactive checkboxes.** AG Grid
infers a cell data type from the data, and a boolean field gets the boolean
renderer — which ignores `valueFormatter` entirely. A tape is a record of what
happened, not a form. Fixed with `cellDataType: 'text'`.

A third, found in the screenshot rather than the numbers: the directional flash was
painting AG Grid's default colour in both directions, because its rule is
`.ag-cell-data-changed { background-color: var(--ag-value-change-value-highlight-background-color) !important }`
and no plain declaration beats an `!important` however specific. Setting that
variable per direction makes AG Grid's own rule paint green for size up and red for
size down, and the flash keeps AG Grid's timing and fade for free. Verified by
sampling computed styles during a run: `rgb(31,157,92)` up, `rgb(208,57,62)` down.

## Reproducing

```sh
cd infra && POSTGRES_PORT=5439 docker compose up -d
cd services/engine && ./gradlew bootRun --args='--spring.profiles.active=load ...'   # see README
./gradlew bootRun --args='--spring.datasource.url=jdbc:postgresql://localhost:5439/tape ...'
cd apps/web && pnpm build && pnpm preview --port 5173
```

Then point a browser at `http://localhost:5173/?speed=1000&autoplay=true`. The
profiling harness itself is not committed — it is fifty lines of CDP glue with
hardcoded paths, and a committed benchmark nobody runs is worse than a documented
method somebody can repeat.
