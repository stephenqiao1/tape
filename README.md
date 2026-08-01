# tape

Market data capture, order book reconstruction, and replay.

The engine ingests LOBSTER message files and reconstructs the limit order book
from them. There is no persistence, no API surface beyond `/health`, and no UI
yet.

> **Read [AGENTS.md](AGENTS.md) before changing anything.** It is the contract for
> this repository — the purity rule for the book core, the test policy, and the
> review checklist for agent-written code.

## Layout

```
services/engine/     Java 21 + Spring Boot 3 (Gradle Kotlin DSL)
apps/web/            React 18 + TypeScript + Vite
infra/               docker-compose.yml, TimescaleDB bootstrap SQL
scripts/             data fetching and other operational scripts
data/                downloaded market data (gitignored)
docs/                architecture notes, data format reference
```

## Prerequisites

- JDK 21 (the Gradle toolchain is pinned to 21; the wrapper is committed, so no
  Gradle install is needed)
- Node 20+ and pnpm 11 (`corepack enable` picks the version from `packageManager`)
- Docker, for the database

## Market data

```sh
./scripts/fetch-data.sh                 # LOBSTER AAPL 2012-06-21 level 10 -> data/raw/
./scripts/fetch-data.sh --official-only # refuse the mirror fallback
./scripts/fetch-data.sh --force         # re-download and re-verify
```

Downloads roughly 110 MB into `data/raw/nasdaq/AAPL/2012-06-21/` and verifies
SHA-256 before anything lands there. Nothing is written if a digest does not
match.

The free sample is **no longer publicly downloadable** — LOBSTER now gates it
behind trial registration, and their server answers `200 OK` with an HTML page for
every path, so an unchecked download silently writes a web page. The script
detects that and falls back to a checksum-pinned mirror; see
[docs/data-format.md](docs/data-format.md) for the full provenance story and for
the field-by-field format reference.

The engine's tests do **not** read `data/` — they use a committed golden prefix
under `services/engine/src/test/resources/golden/`. One extra local-only test
parses the full file when it is present, and is skipped otherwise.

## Engine

```sh
cd services/engine
./gradlew build          # compile + spotless check + tests
./gradlew test           # tests only
./gradlew spotlessApply  # format Java
./gradlew bootRun        # serve on :8080
```

```sh
curl localhost:8080/health
# {"status":"ok"}
```

If `./gradlew` picks the wrong JDK, point it at 21 explicitly:

```sh
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew build   # macOS
```

## Order book

`dev.tape.engine.book` reconstructs the book from a message stream. It is pure —
no Spring, no I/O, no logging, no clock, no randomness — per [AGENTS.md](AGENTS.md)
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
[docs/data-format.md](docs/data-format.md) §10.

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

Schema lives in Flyway migrations under `services/engine/src/main/resources/db`.
Flyway Community has no `undo`, so each migration ships a hand-written counterpart
in `db/undo` and a test proves the pair round-trips against a real database. The
snapshot encoding is specified in
[docs/snapshot-format.md](docs/snapshot-format.md).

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

## Database

```sh
cd infra
docker compose up -d
docker compose ps          # wait for "healthy"
docker compose down        # stop
docker compose down -v     # stop and delete the volume
```

Defaults are `tape`/`tape`/`tape` on port 5432; override with `POSTGRES_USER`,
`POSTGRES_PASSWORD`, `POSTGRES_DB`, `POSTGRES_PORT`.

`infra/init/001_init.sql` runs **once**, against an empty volume. Editing it does
not re-run it — recreate the volume or write a migration.

## CI

`.github/workflows/ci.yml` runs four independent jobs: the Gradle build and test,
plus `pnpm lint`, `pnpm test`, and `pnpm build`. Everything CI runs, you can run
locally with the commands above.
