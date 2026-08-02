# Architecture

Status: scaffold. This records intent and the constraints that follow from it.
No component described below is implemented yet.

## The one goal

A book reconstruction is **reproducible**: the same input bytes produce the same
output book on any machine, at any time, forever. Everything else in this document
is a consequence of that.

## Shape

```
vendor files / feeds
        |
        v
   [ ingest ]  adapter, impure: reads bytes, decodes, normalises
        |
        v   normalised events (immutable records, explicit timestamps)
        |
   [ book core ]  pure: events in, book states out
        |
        +---------> golden-file tests compare states byte-for-byte
        |
        v
   [ store ]  adapter, impure: TimescaleDB hypertables
        |
        v
   [ api ] -----> apps/web
```

The core sits in the middle and touches nothing. Impurity is pushed to the ingest
and store edges, where it is injected as a parameter or a port. See section 1 of
[AGENTS.md](../AGENTS.md) for the rule and the package layout that enforces it.

### Two formats, one seam

`ingest` reads two: LOBSTER CSV and binary NASDAQ TotalView-ITCH 5.0. Both sit
behind `MessageSource`, a **cursor** rather than an iterator — `next()` advances
and the accessors describe the current event — so the binary path can produce a
day of messages without allocating one. Everything downstream sees the same
normalised events from either.

Only the opening of a file is impure; the ITCH decoder itself is arithmetic over a
`ByteBuffer` somebody else mapped, so it lives under the same purity rule as the
book core and is driven in tests from bytes written by hand. See
[docs/itch-format.md](itch-format.md).

### Why the core is pure

- **Replay is testing.** A pure core can be driven from a committed event log and
  diffed against a committed expected state. That is the entire test strategy for
  reconstruction; it stops working the moment the core can read a clock.
- **Determinism is the product.** A book that depends on wall-clock time, map
  iteration order, or a random seed cannot be reconciled against a vendor's own
  reconstruction, which is the only way to know it is right.
- **Speed.** No mocks, no Spring context, no containers. Book tests run in
  milliseconds, so there can be thousands of them.
- **Portability.** The core can later be driven from a backtest harness, a live
  feed, or a CLI without touching it.

The cost is that the core cannot log, cannot time itself, and cannot decide when
"now" is. Those are edge concerns and belong at the edges.

## Time

- Every event carries at least two timestamps: **exchange time** (when the venue
  says it happened) and **receipt time** (when the capture saw it). They are
  different and are never conflated.
- Timestamps are integer nanoseconds since epoch inside the core, `timestamptz`
  (UTC) in the database. No local time anywhere, ever.
- The core never asks what time it is; it is told.

## Numbers

Prices and quantities are scaled integers (`long` ticks and lots) inside the core.
`BigDecimal` appears only at the edges, where a vendor string or a human is
involved. Binary floating point never touches a price.

## Sequencing and gaps

Feeds drop, duplicate, and reorder. The core's contract is to be explicit about it:
a gap is a first-class outcome, not a logged warning. A dropped event is data
corruption, and reconstruction must surface it to the caller rather than absorb it.

## Storage

TimescaleDB (Postgres 16). Market data lives in the `market` schema as hypertables
partitioned on time. Raw captures stay on disk in `data/` — the database holds
normalised events and derived book states, not the vendor's bytes.

Schema lives in versioned migrations owned by `services/engine`.
`infra/init/001_init.sql` only creates extensions and the schema; it runs once
against an empty volume and is not a migration mechanism.

## Web

`apps/web` is a viewer: it reads from the engine's HTTP API and renders book state
and replays. It holds no reconstruction logic. If the UI needs to compute something
about a book, that computation belongs in the core, behind the API.

## Open questions

- Which venue and vendor format to support first; that choice sets the normalised
  event shape.
- Snapshot cadence for replay — full book snapshots versus replay-from-open.
- Whether the golden corpus lives in-repo indefinitely or moves to a pinned,
  checksummed external store once it outgrows review.
